package uz.ovoz.yordamchi

/** A failure whose message is short Uzbek text that can be shown and spoken to the user. */
class UserFacingException(message: String, cause: Throwable? = null) : Exception(message, cause)
