# Ovozli yordamchi

Android telefon uchun o'zbek tilidagi ovozli yordamchi: gapirasiz, u telefon qiladi, SMS yozadi,
Yandex Navigator'da yo'l quradi, YouTube'da musiqa qo'yadi va ovoz bilan javob beradi.

Claude'ga API kalit bilan emas, o'z serveringiz orqali ulanadi. Serverda Claude obunasiga
kirilgan Claude Code ishlaydi.

```
telefon ilovasi  <── WebSocket /phone ──>  server (bridge.py)  <── stdin/stdout ──>  claude -p (obuna)
  mikrofon, STT, TTS                            ^                                        |
  kontaktlar, qo'ng'iroq, SMS                   └────────── MCP, HTTP /mcp ──────────────┘
```

- **Telefon** gapni matnga aylantiradi, serverga yuboradi, javobni ovoz bilan o'qiydi va amallarni bajaradi.
- **Server** matnni Claude Code'ga beradi. Claude'ning yagona asboblari telefon amallari: ularni server
  Claude'ga MCP orqali ko'rsatadi va har bir chaqiruvni telefonga uzatadi.
- Telefonda ham, serverda ham Anthropic API kaliti yo'q. Muhitda `ANTHROPIC_API_KEY` bo'lsa ham,
  server uni Claude Code'ga bermaydi.

## 1. Server

Talablar: Python 3.10+, [uv](https://docs.astral.sh/uv/), Claude Code (`claude`) va obuna bilan kirilgan hisob.

```
cd server
claude auth status          # "authMethod": "claude.ai" bo'lishi kerak; bo'lmasa: claude auth login
copy .env.example .env      # BRIDGE_TOKEN ni to'ldiring
uv sync
uv run python bridge.py
```

Tekshirish (telefonsiz, haqiqiy Claude bilan, obunadan ozgina sarflaydi):

```
uv run python live_check.py
```

Sozlamalar `server/.env` da:

| Kalit | Standart | Ma'nosi |
|---|---|---|
| `BRIDGE_TOKEN` | majburiy | Telefon shu token bilan ulanadi, kamida 16 belgi |
| `BRIDGE_PORT` | 8787 | Port |
| `BRIDGE_MODEL` | haiku | Claude Code modeli: `haiku`, `sonnet`, `opus` |
| `BRIDGE_EFFORT` | low | O'ylash darajasi |
| `BRIDGE_IDLE_TIMEOUT` | 60 | Claude shuncha soniya jim tursa, navbat xato bilan tugaydi |

Telefon serverga qanday yetib boradi:

- **Uy tarmog'i (sinov uchun):** `ws://<kompyuter-ip>:8787/phone`.
- **Yo'lda:** Tailscale kabi VPN (`ws://<tailscale-ip>:8787/phone`) yoki HTTPS proksi ortida `wss://`.
- Portni ochiq internetga shifrlanmagan `ws://` bilan chiqarmang: token ochiq ketadi.

## 2. Ilova

1. `local.properties.example` dan nusxa olib `local.properties` ni to'ldiring: `BRIDGE_URL` va `BRIDGE_TOKEN`
   (server tokeni bilan bir xil).
2. Yig'ish (JDK 17 yoki 21):

   ```
   gradlew.bat :app:assembleDebug
   ```

   APK: `app\build\outputs\apk\debug\app-debug.apk`
3. O'rnatish: APK'ni telefonga ko'chirib oching, yoki `adb install -r app\build\outputs\apk\debug\app-debug.apk`.
4. Birinchi ochilganda oltita ruxsat so'raladi: mikrofon, kontaktlar, qo'ng'iroq, SMS, qo'ng'iroqlar tarixi
   (kim qo'ng'iroq qilganini aytish uchun) va joylashuv ("hozirgi joyni saqla" uchun). Oxirgi ikkitasini
   rad etsangiz, faqat o'sha ikki imkoniyat ishlamaydi.

Token APK ichiga yoziladi, shuning uchun APK'ni birovga bermang.

## Ishlatish

- Ilovani ochib **Gapirish** tugmasini bosing va buyruq ayting.
- Qo'lsiz ishga tushirish: telefon sozlamalarida standart yordamchi ilova sifatida shu ilovani tanlang
  (Samsung: Sozlamalar → Ilovalar → Standart ilovalarni tanlash → Raqamli yordamchi ilovasi).
  Shundan keyin Home tugmasini bosib turish ilovani ochib, darhol tinglashni boshlaydi.
  Ruldagi yoki Bluetooth garnituradagi ovoz tugmasi ham shu ilovani chaqirishi kerak.

Buyruq namunalari:

| Nima | Qanday aytasiz |
|---|---|
| Kontaktga qo'ng'iroq | "Ali akaga telefon qil" |
| Raqamga qo'ng'iroq | "To'qson, bir yuz yigirma uch, qirq besh, oltmish yetti raqamiga telefon qil" (raqamni qaytarib o'qiydi, tasdiqdan keyin teradi) |
| SMS | "Valiga o'n daqiqa kechikaman deb SMS yoz" (o'qib beradi, tasdiqdan keyin yuboradi) |
| Kelgan xabarlar | "Menga qanday xabarlar keldi?", "Oxirgi xabarni qayta o'qi" (SMS, Telegram, WhatsApp) |
| O'tkazib yuborilgan qo'ng'iroqlar | "Menga kim qo'ng'iroq qildi?", keyin "Unga qayta qo'ng'iroq qil" (oxirgi ikki kun) |
| Navigator | "Chorsu bozoriga navigator yoq" |
| Joyni saqlash | "Hozirgi joyni uy deb saqla", "Ish manzilim Amir Temur ko'chasi 107 deb saqla" |
| Saqlangan joyga borish | "Uyga olib bor", "Ishga navigator yoq" |
| Musiqa | "Sherali Jo'rayevning Karvon qo'shig'ini qo'y" |
| Ilovani ochish | "Telegramni och" |
| Budilnik | "Ertalab yetti yarimga budilnik qo'y" (soatning eng yaqin shu vaqtiga) |
| Taymer | "O'n daqiqaga taymer qo'y" |
| Ovoz balandligi | "Ovozni balandlat", "Ovozni pasaytir", "Ovozni ellik foiz qil", "Ovozni o'chir" |

### Kelgan xabarlarni o'qib berish

1. Ilovadagi **"Xabarlarni o'qish uchun bildirishnomalarga ruxsat bering"** tugmasini bosib, ro'yxatdan
   shu ilovani yoqing. Ruxsat berilgach tugma yo'qoladi.
2. Shundan keyin "Menga qanday xabarlar keldi?" deb so'rasangiz, o'qib beradi.
3. **"Kelgan xabarlarni o'zi o'qib bersin"** belgisini yoqsangiz, har bir yangi xabar kelishi bilan
   so'ramasangiz ham o'qiydi. Standart holatda o'chiq: yo'lovchilar oldida shaxsiy xabar va SMS kodlari
   ovoz chiqarib o'qilishini xohlamasligingiz mumkin. Ovozli seans yoki qo'ng'iroq paytida o'qimaydi.

Ilova faqat u ishlab turganda kelgan xabarlarni ko'radi (oxirgi 30 tasi, faqat xotirada).

### Qulflangan ekran

Ilova qulf ustida ochiladi. Qulflangan telefonda qo'ng'iroq qilish mumkin; SMS yozish va xabarlarni
o'qish uchun telefon ochiq bo'lishi kerak, navigator va YouTube esa qulf ochilgach ochiladi.
Mashinada qulaylik uchun Samsung'dagi Smart Lock'ni yoqing (Sozlamalar → Qulf ekrani → Smart Lock →
Ishonchli qurilmalar → mashina Bluetooth'i): mashinaga ulangan paytda telefon ochiq turadi.

## Xavfsizlik qoidalari

Telefonda, kodda majburlangan (Claude qanday javob bermasin):

- Kontaktga qo'ng'iroq va SMS faqat kontaktlardan topilgan odamga ketadi.
- SMS avval o'qib beriladi va siz keyingi gapingizda tasdiqlagandan keyingina yuboriladi.
- Aytib terilgan raqam ham avval qaytarib o'qiladi va tasdiqdan keyingina teriladi.
- Kelgan xabarlarning matni telefondan chiqmaydi: uni telefonning o'zi o'qiydi, Claude'ga faqat nechta
  xabar borligi va kimdan ekani aytiladi. Shu sabab xabar ichidagi "buyruq"lar Claude'ga yetib bormaydi.
- Qulflangan telefonda xabarlar va o'tkazib yuborilgan qo'ng'iroqlar o'qilmaydi, SMS yozilmaydi.
- Kontaktlarning va qo'ng'iroq qilganlarning raqamlari telefondan chiqmaydi: serverga va Claude'ga faqat
  ismlar boradi, notanish raqamning esa faqat oxirgi to'rt raqami. Qayta qo'ng'iroq raqamsiz, havola orqali qilinadi.
- Saqlangan joylarning koordinatalari telefonda turadi; Claude'ga faqat nomlari ("uy", "ish") boradi.
- Aytgan gaplaringiz, aytib terilgan raqam, saqlash uchun aytilgan manzil va SMS matni serverga va Claude'ga boradi.

Serverda:

- Claude Code ichki asboblarsiz ishga tushadi (`--tools ""`): buyruq qatori, fayllar, internet yo'q.
  Unda faqat telefon e'lon qilgan asboblar bor.
- `/phone` token bilan, `/mcp` esa har ishga tushishda yangilanadigan alohida sir bilan himoyalangan.
- Bir vaqtda bitta telefon ulanadi; yangi ulanish eskisini uzadi.

## Nima tekshirilgan, nima yo'q

Tekshirilgan (kompyuterda):

- Server: 12 ta test, soxta Claude bilan (token, MCP orqali asbob uzatish, limit, jim qolish, API kalit o'tmasligi).
- Ilova: 56 ta unit test (ism qidiruvi, SMS va raqam tasdig'i, xabarlar, qulf qoidalari, budilnik, ovoz,
  saqlangan joylar, o'tkazib yuborilgan qo'ng'iroqlar, server bilan protokol).
- Butun zanjir jonli: ilova kodi → server → obunadagi haqiqiy Claude Code. Yuqoridagi jadvaldagi hamma buyruq
  turi (10 ta ssenariy) ikki marta ketma-ket to'g'ri ishladi; `haiku` bilan javob vaqti taxminan 1–4 soniya.
  Bu sinovda telefon soxta: amallar haqiqatda bajarilmaydi, faqat to'g'ri amal so'ralgani tekshiriladi.
- APK yig'iladi.

Tekshirilmagan (telefonda sinash kerak):

| Nima | Nega muhim | Ishlamasa |
|---|---|---|
| Google nutq tanish o'zbekchani qo'llashi | Butun zanjir shunga bog'liq | `speech/SpeechToText.kt` da bulutli STT'ga almashtiriladi |
| Telefonda o'zbekcha TTS ovozi borligi | Bo'lmasa ruscha ovoz kirill yozuvida o'qiydi (sifati past) | `AZURE_SPEECH_KEY` kiriting |
| Yandex Navigator `yandexnavi://` havolalari | Rasmiy hujjatdan tasdiqlanmagan | `device/AndroidDevice.kt` da havola tuzatiladi |
| Standart yordamchi sifatida tanlanishi | Qo'lsiz ishga tushirish shunga bog'liq | VoiceInteractionService qo'shish kerak bo'ladi |
| Ruldagi ovoz tugmasi | Mashinaga bog'liq | Ekrandagi tugma ishlatiladi |
| Mobil internetda serverga ulanish | Yo'lda ishlashi shunga bog'liq | VPN yoki `wss://` sozlanadi |
| Bildirishnomalardan xabarni ajratib olish | Telegram, WhatsApp va SMS ilovalari bildirishnomani har xil tuzadi | `messages/MessageListener.kt` dagi `parse` tuzatiladi |
| Qulf ustida ochilish va qulfdan qo'ng'iroq | Samsung'ning qulf ekrani xatti-harakatiga bog'liq | Telefonni ochib ishlatiladi |
| Budilnik va taymer Samsung Soat ilovasida ekransiz qo'yilishi | Ilova standart Android buyrug'ini yuboradi; Samsung uni qanday bajarishi sinalmagan | Soat ilovasi ochilib qoladi, tasdiqni qo'lda bosasiz |
| Ilova nomlarini topish | Ilova nomlari telefonda o'zbekcha, ruscha yoki inglizcha bo'lishi mumkin | Nomni telefonda yozilganidek aytasiz |
| Joylashuvni aniqlash | "Hozirgi joyni saqla" GPS'ga bog'liq, bino ichida kechikishi mumkin | Manzilni aytib saqlaysiz |

Ekranning tepasidagi kichik qator qaysi STT, TTS va server ishlayotganini ko'rsatadi.

### Testlar

```
cd server && uv run pytest                 # server, soxta Claude bilan
gradlew.bat :app:testDebugUnitTest          # ilova
```

Butun zanjirni jonli sinash (server ishlab turgan bo'lishi kerak, obunadan ozgina sarflaydi):

```
set RUN_LIVE_TEST=1
set BRIDGE_URL=ws://127.0.0.1:8787/phone
set BRIDGE_TOKEN=<server/.env dagi token>
gradlew.bat :app:testDebugUnitTest --tests "*BridgeLiveTest*"
```

## Ma'lum cheklovlar

- Obuna limiti boshqa ishlaringiz bilan umumiy: limit tugasa yordamchi "obuna limiti tugagan" deydi.
- Serverdagi Claude Code logini eskirsa (`claude auth status`), yordamchi ishlamay qoladi.
- Chaqiruv so'zi ("Hey ...") yo'q: tugma yoki yordamchi chaqiruvi bilan ishga tushadi.
- YouTube'da video o'zi boshlanishi uchun `YOUTUBE_API_KEY` kerak; busiz qidiruv natijalari ochiladi.
- Bir kontaktda bir nechta raqam bo'lsa, asosiy (yoki birinchi) raqam ishlatiladi.
- Budilnik faqat soat va daqiqa bilan qo'yiladi (eng yaqin shu vaqtga): "juma kuni" yoki "har kuni" deb bo'lmaydi.
  Budilnik va taymerni ovoz bilan o'chirish yo'q.
- Bir javobda bitta amal: "navigatorni yoq va musiqa qo'y" desangiz, faqat bittasini bajaradi.
- Ovoz balandligi media ovozini o'zgartiradi (musiqa, navigator, yordamchining ovozi); qo'ng'iroq jiringlashini emas.
- Saqlangan joyni ovoz bilan o'chirish yo'q; shu nom bilan qayta saqlasangiz, eskisi almashtiriladi.
- Xabarlarga javob yozish, Telegram'da xabar yuborish va qo'ng'iroqqa javob berish hali yo'q.
- Xabar matni Claude'ga berilmagani uchun "Ali nima deb yozdi, qisqacha ayt" kabi savollarga javob bermaydi:
  xabarni faqat to'liq o'qiydi.
- Ruscha xabarlar o'zbekcha ovoz bilan o'qilganda talaffuz yomon chiqadi.
- Android 13 va undan yuqorida qo'lda o'rnatilgan ilovaga bildirishnoma ruxsatini berish uchun avval
  ilova ma'lumotlarida "cheklangan sozlamalarga ruxsat" yoqilishi kerak.

## Tuzilishi

```
server/
  bridge.py            WebSocket /phone, MCP /mcp, Claude Code jarayoni
  system_prompt.md     yordamchi uchun ko'rsatma
  live_check.py        telefonsiz jonli tekshiruv
  tests/               soxta Claude bilan testlar

app/src/main/java/uz/ovoz/yordamchi/
  MainActivity.kt        ekran, ruxsatlar, ishga tushirish
  Assistant.kt           bitta ovozli seans: tingla → o'yla → gapir
  llm/BridgeBrain.kt     server bilan WebSocket aloqa
  tools/ToolExecutor.kt  asboblar va xavfsizlik qoidalari
  tools/ContactMatcher.kt  ism bo'yicha kontakt qidiruvi
  tools/Places.kt          saqlangan joylar ("uy", "ish")
  messages/MessageListener.kt  bildirishnomalardan xabarlarni oladi, o'qib beradi
  messages/MessageInbox.kt     oxirgi kelgan xabarlar (faqat xotirada)
  text/UzText.kt         kirill/lotin normallashtirish
  device/AndroidDevice.kt  kontaktlar, qo'ng'iroq, SMS, navigator, YouTube
  speech/SpeechToText.kt   STT interfeysi + telefon tanituvchisi
  speech/Speaker.kt        TTS interfeysi + telefon ovozi + Azure
```

Telefon ↔ server xabarlari (JSON):

| Yo'nalish | Xabar |
|---|---|
| telefon → server | `hello {tools}`, `session_start`, `user {text}`, `tool_result {id, text, is_error}`, `session_end` |
| server → telefon | `tool_call {id, name, input}`, `reply {text}`, `error {code, message}` |
