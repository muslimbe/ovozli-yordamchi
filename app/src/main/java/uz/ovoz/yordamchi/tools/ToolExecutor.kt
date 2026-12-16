package uz.ovoz.yordamchi.tools

import uz.ovoz.yordamchi.messages.MessageInbox

/**
 * An action that has been checked and is ready to start.
 * [launch] is null when nothing can be started (for example the app is not installed).
 */
class Prepared(val summary: String, val launch: (() -> Unit)?)

/** A call the user did not answer. [name] is null when the caller is not in the contacts. */
data class MissedCall(val name: String?, val number: String, val whenText: String)

/** Everything the assistant can do on the phone. Implemented by AndroidDevice, faked in tests. */
interface Device {
    suspend fun contacts(): List<Contact>
    suspend fun sendSms(number: String, text: String)
    fun prepareCall(number: String): Prepared

    /** Route to [point] when it is known, otherwise to the place found by the text. */
    suspend fun prepareNavigation(destination: String, point: GeoPoint?): Prepared
    suspend fun prepareMusic(query: String): Prepared
    fun prepareAlarm(hour: Int, minute: Int): Prepared
    fun prepareTimer(seconds: Int): Prepared
    suspend fun prepareOpenApp(name: String): Prepared

    /** Media volume, 0 to 100. */
    fun volumePercent(): Int
    fun setVolumePercent(percent: Int)

    /** Where the phone is now, or null without permission or a position fix. */
    suspend fun currentLocation(): GeoPoint?

    /** Recent missed calls, newest first, or null without the call-log permission. */
    suspend fun missedCalls(): List<MissedCall>?

    /** True when the phone is locked and needs a PIN, pattern or fingerprint to open. */
    fun isLocked(): Boolean

    /** True when the user has let the app see notifications, which is how messages are read. */
    fun canReadMessages(): Boolean
}

/** A tool as shown to the model. Every parameter is a required string. */
class ToolSpec(val name: String, val description: String, val params: Map<String, String> = emptyMap())

class ToolResult(val text: String, val isError: Boolean = false)

/**
 * Runs the model's tool calls and enforces the rules that must not depend on the model
 * behaving well:
 *  - people are called and texted only through refs returned by find_contact or missed_calls;
 *  - an SMS is sent, and a dictated number is called, only after the user has spoken again
 *    since the draft was made;
 *  - while the phone is locked, messages and missed calls are not read out and SMS are not written;
 *  - the text of incoming messages is spoken by the phone and never given to the model;
 *  - actions that take over the screen are queued and start after the reply is spoken.
 */
class ToolExecutor(
    private val device: Device,
    private val inbox: MessageInbox = MessageInbox(),
    private val places: PlaceStore = MemoryPlaceStore(),
) {

    /** Built fresh for every session, because the navigate tool lists the places saved so far. */
    val specs: List<ToolSpec>
        get() = listOf(
            ToolSpec(
                "find_contact",
                "Search the phone's contacts by name. Returns candidates with a ref to use in " +
                    "call_contact and prepare_sms, and how each matched: exact (the same name), " +
                    "partial (the contact's name has extra words, as \"Ali aka\" for \"Ali\") or " +
                    "similar (only looks alike). Pass the name in its base form, without Uzbek " +
                    "case suffixes.",
                mapOf("name" to "Contact name as the user said it, e.g. \"Alisher aka\""),
            ),
            ToolSpec(
                "call_contact",
                "Queue a phone call to a person. The call starts right after your reply is spoken.",
                mapOf("ref" to "A ref returned by find_contact or missed_calls, e.g. \"c1\""),
            ),
            ToolSpec(
                "prepare_number_call",
                "Save a phone number the user dictated, for a call to someone who is not in the " +
                    "contacts. Nothing is dialled. Afterwards read the number back digit by digit " +
                    "and ask the user to confirm.",
                mapOf("number" to "The number in digits, e.g. \"901234567\" or \"+998901234567\""),
            ),
            ToolSpec(
                "confirm_number_call",
                "Queue the call to the saved number. Only works after the user has confirmed in a new utterance.",
            ),
            ToolSpec(
                "missed_calls",
                "List the calls the user missed in the last two days, with a ref for calling each one back.",
            ),
            ToolSpec(
                "prepare_sms",
                "Save an SMS draft. Nothing is sent. Afterwards read the recipient and the text " +
                    "back to the user and ask them to confirm.",
                mapOf(
                    "ref" to "A ref returned by find_contact",
                    "text" to "The message text in Uzbek",
                ),
            ),
            ToolSpec(
                "confirm_sms",
                "Send the saved SMS draft. Only works after the user has confirmed in a new utterance.",
            ),
            ToolSpec(
                "read_messages",
                "Have the phone read incoming messages (SMS, Telegram, WhatsApp) aloud. The phone " +
                    "speaks them itself right after your reply; you are told only how many there " +
                    "are and who they are from.",
                mapOf("which" to "\"new\" for messages not read out yet, \"last\" to repeat the most recent one"),
            ),
            ToolSpec(
                "navigate",
                "Queue a route in Yandex Navigator. It opens right after your reply is spoken. " +
                    "For a place the user has saved, pass its name. " + savedPlacesNote(),
                mapOf("destination" to "A saved place name, or a place name or address, e.g. \"Chorsu bozori, Toshkent\""),
            ),
            ToolSpec(
                "save_place",
                "Remember a place under a short name so the user can later say just that name to navigate there.",
                mapOf(
                    "name" to "Short name in its base form, e.g. \"uy\", \"ish\", \"ota-onam\"",
                    "address" to "The address or place name the user gave",
                ),
            ),
            ToolSpec(
                "save_current_place",
                "Remember where the phone is right now under a short name, e.g. when the user says " +
                    "\"hozirgi joyni uy deb saqla\".",
                mapOf("name" to "Short name in its base form, e.g. \"uy\""),
            ),
            ToolSpec(
                "play_music",
                "Queue a song or video on YouTube. It opens right after your reply is spoken.",
                mapOf("query" to "What to play: song title, artist, or both"),
            ),
            ToolSpec(
                "open_app",
                "Queue opening an installed app by its name. It opens right after your reply is spoken.",
                mapOf("name" to "App name in its base form, e.g. \"Telegram\""),
            ),
            ToolSpec(
                "set_alarm",
                "Queue an alarm for the next time the clock shows the given time. It is set right after your reply is spoken.",
                mapOf("time" to "24-hour time as HH:MM, e.g. \"07:00\""),
            ),
            ToolSpec(
                "set_timer",
                "Queue a countdown timer. It starts right after your reply is spoken.",
                mapOf("seconds" to "Length in seconds, e.g. \"600\" for ten minutes"),
            ),
            ToolSpec(
                "set_volume",
                "Change the media volume, which is also the volume of your own voice. Takes effect at once.",
                mapOf("level" to "\"up\", \"down\", \"mute\", \"max\", or a percentage from 0 to 100"),
            ),
        )

    private fun savedPlacesNote(): String {
        val names = places.all().map { it.name }
        return if (names.isEmpty()) {
            "No places are saved yet; if the user asks for home or work, offer to save it first."
        } else {
            "Saved places: ${names.joinToString(", ")}."
        }
    }

    private class SmsDraft(val contact: Contact, val text: String, val turn: Int)
    private class NumberDraft(val number: String, val turn: Int)

    private val refs = LinkedHashMap<String, Contact>()
    private var turn = 0
    private var smsDraft: SmsDraft? = null
    private var numberDraft: NumberDraft? = null
    private var pendingLaunch: (() -> Unit)? = null
    private val pendingSpeech = mutableListOf<String>()

    fun reset() {
        refs.clear()
        turn = 0
        smsDraft = null
        numberDraft = null
        pendingLaunch = null
        pendingSpeech.clear()
    }

    /** Call once for every user utterance, before the model sees it. */
    fun onUserTurn() {
        turn++
    }

    /** The queued screen action, if any. Clears it. */
    fun takePendingLaunch(): (() -> Unit)? = pendingLaunch.also { pendingLaunch = null }

    /** Sentences the phone must say itself after the model's reply. Clears them. */
    fun takePendingSpeech(): List<String> = pendingSpeech.toList().also { pendingSpeech.clear() }

    suspend fun execute(name: String, input: Map<*, *>): ToolResult = try {
        when (name) {
            "find_contact" -> findContact(input.text("name"))
            "call_contact" -> callContact(input.text("ref"))
            "prepare_number_call" -> prepareNumberCall(input.text("number"))
            "confirm_number_call" -> confirmNumberCall()
            "missed_calls" -> missedCalls()
            "prepare_sms" -> prepareSms(input.text("ref"), input.text("text"))
            "confirm_sms" -> confirmSms()
            "read_messages" -> readMessages(input.text("which"))
            "navigate" -> navigate(input.text("destination"))
            "save_place" -> savePlace(SavedPlace(input.text("name"), address = input.text("address")))
            "save_current_place" -> saveCurrentPlace(input.text("name"))
            "play_music" -> queue(device.prepareMusic(input.text("query")))
            "open_app" -> queue(device.prepareOpenApp(input.text("name")))
            "set_alarm" -> setAlarm(input.text("time"))
            "set_timer" -> setTimer(input.text("seconds"))
            "set_volume" -> setVolume(input.text("level"))
            else -> ToolResult("Unknown tool: $name", isError = true)
        }
    } catch (e: BadInput) {
        ToolResult(e.message ?: "Bad input", isError = true)
    }

    // --- People ---------------------------------------------------------------------------

    private suspend fun findContact(name: String): ToolResult {
        val matches = ContactMatcher.find(name, device.contacts())
        if (matches.isEmpty()) {
            return ToolResult("No contact matches \"$name\". Ask the user to repeat the name.")
        }
        val lines = matches.map { "ref=${refFor(it.contact)} name=\"${it.contact.name}\" match=${it.kind.name.lowercase()}" }
        return ToolResult(lines.joinToString("\n"))
    }

    private fun refFor(contact: Contact): String =
        refs.entries.firstOrNull { it.value.id == contact.id }?.key
            ?: "c${refs.size + 1}".also { refs[it] = contact }

    private fun callContact(ref: String): ToolResult {
        val contact = contact(ref)
        return queue(device.prepareCall(contact.number), "Call to ${contact.name}: ")
    }

    private fun prepareNumberCall(raw: String): ToolResult {
        val number = PhoneNumber.normalize(raw)
            ?: throw BadInput("\"$raw\" is not a phone number. Ask the user to say the number again.")
        numberDraft = NumberDraft(number, turn)
        return ToolResult(
            "Number $number saved, NOT dialled. Read it back to the user digit by digit and ask " +
                "for confirmation. Call confirm_number_call only after they say yes.",
        )
    }

    private fun confirmNumberCall(): ToolResult {
        val current = numberDraft ?: return ToolResult("There is no saved number.", isError = true)
        if (current.turn == turn) return notConfirmedYet()
        val result = queue(device.prepareCall(current.number), "Call to ${current.number}: ")
        if (!result.isError) numberDraft = null
        return result
    }

    private suspend fun missedCalls(): ToolResult {
        requireUnlocked("list missed calls")
        val calls = device.missedCalls() ?: return ToolResult(
            "The app has no call-log permission. Tell the user to allow it in the phone's settings for this app.",
            isError = true,
        )
        if (calls.isEmpty()) return ToolResult("There are no missed calls in the last two days.")

        val byCaller = LinkedHashMap<String, MutableList<MissedCall>>()
        for (call in calls) byCaller.getOrPut(PhoneNumber.normalize(call.number) ?: "") { mutableListOf() } += call

        val lines = byCaller.entries.take(MAX_MISSED_CALLERS).map { (number, list) ->
            val newest = list.first()
            if (number.isEmpty()) {
                "name=\"yashirin raqam\" when=\"${newest.whenText}\" calls=${list.size} (cannot be called back)"
            } else {
                // Numbers stay on the phone; an unknown caller is described by its last digits.
                val name = newest.name ?: "noma'lum raqam, oxiri ${number.takeLast(4)}"
                val ref = refFor(Contact(-1L - (number.hashCode().toLong() and 0x7fffffffL), name, number))
                "ref=$ref name=\"$name\" when=\"${newest.whenText}\" calls=${list.size}"
            }
        }
        return ToolResult(lines.joinToString("\n") + "\nNewest first. To call someone back, use call_contact with the ref.")
    }

    // --- Messages -------------------------------------------------------------------------

    private fun prepareSms(ref: String, text: String): ToolResult {
        val contact = contact(ref)
        requireUnlocked("write an SMS")
        smsDraft = SmsDraft(contact, text, turn)
        return ToolResult(
            "Draft saved for ${contact.name}, NOT sent. Read the recipient and the text back " +
                "to the user and ask for confirmation. Call confirm_sms only after they say yes.",
        )
    }

    private suspend fun confirmSms(): ToolResult {
        val current = smsDraft ?: return ToolResult("There is no SMS draft.", isError = true)
        if (current.turn == turn) return notConfirmedYet()
        requireUnlocked("send an SMS")
        smsDraft = null
        return try {
            device.sendSms(current.contact.number, current.text)
            ToolResult("SMS sent to ${current.contact.name}.")
        } catch (e: Exception) {
            ToolResult("SMS was not sent: ${e.message}", isError = true)
        }
    }

    private fun readMessages(which: String): ToolResult {
        requireUnlocked("read messages")
        if (!device.canReadMessages()) {
            return ToolResult(
                "The app has no notification access, so it cannot see messages. Tell the user " +
                    "to tap the notification access button in the app.",
                isError = true,
            )
        }
        val messages = when (which.lowercase()) {
            "new" -> inbox.unread()
            "last" -> listOfNotNull(inbox.last())
            else -> throw BadInput("\"which\" must be \"new\" or \"last\".")
        }
        if (messages.isEmpty()) {
            return ToolResult(if (which.lowercase() == "new") "There are no new messages." else "No messages have arrived.")
        }
        val spoken = messages.takeLast(MAX_MESSAGES_READ)
        pendingSpeech += spoken.map(MessageInbox::spoken)
        inbox.markRead(messages)

        val from = spoken.joinToString("; ") { "${it.sender} (${it.app})" }
        val skipped = messages.size - spoken.size
        return ToolResult(
            "${messages.size} message(s). The phone reads ${if (skipped > 0) "the latest ${spoken.size}" else "them"} " +
                "aloud right after your reply. From: $from. Reply with only a short lead-in " +
                "such as how many messages there are. You do not know what they say, so do not describe their content.",
        )
    }

    // --- Places ---------------------------------------------------------------------------

    private suspend fun navigate(destination: String): ToolResult {
        val place = Places.find(destination, places.all())
        val prepared = when {
            place?.point != null -> device.prepareNavigation(place.name, place.point)
            place?.address != null -> device.prepareNavigation(place.address, null)
            else -> device.prepareNavigation(destination, null)
        }
        return queue(prepared)
    }

    private fun savePlace(place: SavedPlace): ToolResult {
        places.save(place)
        return ToolResult("Saved \"${place.name}\". The user can now ask to navigate to it by that name.")
    }

    private suspend fun saveCurrentPlace(name: String): ToolResult {
        val point = device.currentLocation() ?: return ToolResult(
            "The current location is not available: the location permission is missing or there " +
                "is no position fix yet. Nothing was saved.",
            isError = true,
        )
        return savePlace(SavedPlace(name, point = point))
    }

    // --- Clock and volume -----------------------------------------------------------------

    private fun setAlarm(time: String): ToolResult {
        val match = Regex("""^(\d{1,2})[:.](\d{2})$""").matchEntire(time.trim())
        val hour = match?.groupValues?.get(1)?.toInt()
        val minute = match?.groupValues?.get(2)?.toInt()
        if (hour == null || minute == null || hour > 23 || minute > 59) {
            throw BadInput("\"$time\" is not a time. Use 24-hour HH:MM, e.g. 07:00.")
        }
        return queue(device.prepareAlarm(hour, minute))
    }

    private fun setTimer(raw: String): ToolResult {
        val seconds = raw.trim().toIntOrNull()
        if (seconds == null || seconds !in 1..MAX_TIMER_SECONDS) {
            throw BadInput("\"$raw\" is not a timer length. Give whole seconds, from 1 to $MAX_TIMER_SECONDS.")
        }
        return queue(device.prepareTimer(seconds))
    }

    private fun setVolume(level: String): ToolResult {
        val before = device.volumePercent()
        val target = when (val wanted = level.trim().lowercase()) {
            "up" -> before + VOLUME_STEP
            "down" -> before - VOLUME_STEP
            "mute" -> 0
            "max" -> 100
            else -> wanted.removeSuffix("%").trim().toIntOrNull()
                ?: throw BadInput("\"level\" must be \"up\", \"down\", \"mute\", \"max\" or a percentage from 0 to 100.")
        }
        device.setVolumePercent(target.coerceIn(0, 100))
        return ToolResult("Volume changed from $before to ${device.volumePercent()} percent.")
    }

    // --- Shared ---------------------------------------------------------------------------

    private fun queue(prepared: Prepared, prefix: String = ""): ToolResult {
        val launch = prepared.launch ?: return ToolResult(prefix + prepared.summary, isError = true)
        if (pendingLaunch != null) {
            return ToolResult("Another action is already queued. Only one can start per reply.", isError = true)
        }
        pendingLaunch = launch
        return ToolResult(prefix + prepared.summary)
    }

    private fun notConfirmedYet() = ToolResult(
        "Not done: the user has not answered since it was saved. Read it back, ask, and wait for their reply.",
        isError = true,
    )

    private fun requireUnlocked(action: String) {
        if (device.isLocked()) {
            throw BadInput("The phone is locked, so the assistant may not $action. Tell the user to unlock the phone first.")
        }
    }

    private fun contact(ref: String): Contact =
        refs[ref] ?: throw BadInput("Unknown ref \"$ref\". Call find_contact first and use a ref it returns.")

    private class BadInput(message: String) : Exception(message)

    /** A required parameter. Numbers are accepted too: models sometimes send 600 instead of "600". */
    private fun Map<*, *>.text(key: String): String {
        val text = when (val value = this[key]) {
            is String -> value.trim()
            is Double, is Float -> (value as Number).toDouble().let { if (it % 1.0 == 0.0) it.toLong().toString() else it.toString() }
            is Number -> value.toString()
            else -> ""
        }
        return text.ifEmpty { throw BadInput("Missing required parameter \"$key\".") }
    }

    private companion object {
        const val MAX_MESSAGES_READ = 5
        const val MAX_MISSED_CALLERS = 5
        const val MAX_TIMER_SECONDS = 86_400
        const val VOLUME_STEP = 20
    }
}
