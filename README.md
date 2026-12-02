# Messages (formerly 22 Text): Ed22's SMS/MMS app for Android

**Messages** is a full SMS and MMS messaging app for Ed22 phones. Since 1.0.5 (Ryan t648u) the app shows as "Messages" on the phone; the repo, the package `org.ed22.text22`, the itemId `text22`, the data paths (`22text:{date}`, `private/22text`) and the signing key stay as they are, so it updates over 22 Text 1.0.4 and keeps its data. Below, "22 Text" means this app.

**Look (t649u):** a blue-to-brown fade background with A Phone's colors (`res/values/colors.xml`: blue `#6CC8FD`, cream `#FDF8F0`, gold `#FDD496`, navy text `#0A2A4A`/`#1A4468`, accent `#0B5FFF`; brown `#C49A6C` at the bottom). It works like **22 Web**: it has no sign-in of its own. The **Little Explorer kiosk** (`org.ed22.kiosk`) says which child is using the phone and writes that child's messaging day to Ed22.

## No sign-in: the Little Explorer kiosk is the account (1.0)

- **The kiosk says who the child is.** 22 Text asks the kiosk on start, when the conversation list opens, before logging each message (if the last answer is over a minute old) and every 15 minutes (`KioskLink`, generic app bridge `content://org.ed22.kiosk.apps`, method `status` -> `{signedIn, studentId}`). Every logged message carries that `studentId` (studentId only, never childId). If there's no kiosk or nobody is signed in, the message has no student and stays local only. The managed `student_id` is the fallback.
- **Each day goes through the kiosk.** One putDay per child per local day (more if it carries over 400 messages), at most every 15 minutes, plus right away for a flagged picture or an emergency text, and only when something changed. The kiosk writes the **day row** to `students/{studentId}/team/portfolio/activity/22text:{YYYY-MM-DD}` under `installs.{installId}` (counts and flag categories only, team-visible like all activity), then each new or changed **message doc** to `students/{studentId}/private/22text/messages/{installId}_{logSeq}` (contact, text, picture metadata; only the student's createdBy parent can read it). `ok` marks them sent; `denied not_creator` (messages refused, e.g. before the private rule is deployed) holds the messages and retries them once a day; any other `denied` drops that day. See **REPORTING-SPEC.md** for the contract.
- **Both sides check each other.** 22 Text only talks to the provider if it belongs to `org.ed22.kiosk` signed with the Little Explorer release cert (`20b1728d…c549`). The kiosk only answers packages in its registry (`AppBridgePlan.TOOLS`) signed with their pinned cert. 22 Text's release cert (`1f2cdf9b…4cda`) is pinned there (PR #29).
- **Unread count for the kiosk banner.** After start, an incoming SMS/MMS, mark-read, and when the conversation list resumes, 22 Text pushes `putUnread` `{count, sender?}` (latest sender display name, never a message body) to the kiosk. Little Explorer draws its own banner and keeps the status bar off. This needs a matching Little Explorer release.
- **No banner, no intro, no "what is recorded" dialog.** Parents see the day in Ed22 (/me Activity).
- **Picture checks stay on the phone.** Only flagged pictures are listed, as metadata inside the day entry (type, size, dHash, explicit/suggestive, action). Entries are capped at 600 KB (UTF-8), and pixel-like strings in text (`data:…/`, `blob:`, `;base64,`) are neutralised. The files themselves are never sent. There's no separate filterCheck call (yet).
- **Direct reporting is off by default.** The original direct upload to `report_endpoint` (every message plus a daily summary, signed with `device_token`) only runs when IT sets a managed `device_token`.
- **Icon:** `branding/22text-logo.png` -> `python3 tools/make_icons.py`. This is an interim logo built from the 22 Web mark.

## Building the APK

Every push to `main` runs **Build APK** (`.github/workflows/build.yml`, the same as 22 Web). It does the following:

- fetches the pinned model with `scripts/fetch_model.sh` (GantMan nsfw_model 1.2.0, the same file as 22 Web);
- runs the unit tests;
- builds a release APK signed with the repository secrets `ED22_KEYSTORE_B64`, `ED22_KEYSTORE_PASSWORD`, `ED22_KEY_ALIAS` and `ED22_KEY_PASSWORD`;
- publishes the GitHub Release `build-<n>` with `ed22-22text.apk`, `ed22-22text-<n>.apk`, a `.sha256` for each, and `update.json`.

`versionName` = `text22.versionBase` + `.` + the run number. Without the keystore secret the APK is debug-signed and isn't published.

For a local build, run `./build-apk.sh` for a release build, or `./gradlew :app:testDebugUnitTest :app:assembleDebug` for a debug build. Both need JDK 17+ and the Android SDK.

---

## Direct reporting (only with a managed `device_token`)

Everything in this section applies only when IT sets `device_token`. Normally the kiosk hand-off above is the only reporting path.

### Message batches

Batches are sent with `X-Ed22-Report-Kind: messages`:

```json
{
  "schema": "org.ed22.22text.messages/1",
  "generatedAt": "2026-11-29T17:02:11Z",
  "timezone": "America/Phoenix",
  "device": { "deviceId": "PHONE-0412", "schoolId": "ED22-AZ-001", "studentId": "S-1234", "app": "22Text", "appVersion": "1.0.0", "platform": "android" },
  "messages": [
    { "logSeq": 812, "loggedAt": "2026-11-29T17:01:58Z", "type": "message",
      "direction": "in", "transport": "sms", "from": "+15551234567", "to": [],
      "body": "Practice moved to 4pm", "sentAt": "2026-11-29T17:01:55Z",
      "subscriptionId": 1, "threadId": 14, "status": "received", "attachments": [],
      "codesRedacted": false, "emergency": false, "providerUri": "content://sms/2231" },
    { "logSeq": 815, "type": "message", "direction": "in", "transport": "mms", "from": "+15557654321",
      "to": ["+15550001111"], "body": "look", "status": "received",
      "attachments": [{ "contentType": "image/jpeg", "sizeBytes": 184233, "sha256": "…", "dHash": "c3e1f0f8781c0e07",
                        "scores": { "drawings": 0.01, "hentai": 0.02, "neutral": 0.03, "porn": 0.9, "sexy": 0.04 }, "action": "hidden" }] },
    { "logSeq": 816, "type": "message_status", "providerUri": "content://sms/2232", "status": "failed", "resultCode": 1 }
  ],
  "integrity": { "logId": "…", "chainOk": true, "headSeq": 816, "headHash": "…", "keyProtection": "android-keystore" }
}
```

**Message records.** Sent messages appear as `status: "queued"` when they're sent. A matching `message_status` record (`sent`, `failed` or `delivered`) follows. Blocked sends appear with `status: "send_blocked"`.

**Attachment actions:**
- `hidden`: received, explicit, hidden on the phone
- `send_blocked`: explicit, the student was stopped from sending it
- `reported`: questionable, so it's shown but flagged
- `null`: nothing was found

**Daily summaries** are sent with `X-Ed22-Report-Kind: daily-summary` and schema `org.ed22.22text.daily-summary/1`. Each one includes received, sent, SMS and MMS counts, failures, blocked sends, hidden and flagged pictures, emergency messages, top 25 contacts, events (lost default-app status, tamper detection), and integrity. It also reports `isDefaultSmsApp`. If that is false, texts are bypassing 22Text.

**Request headers** match 22Web: `Authorization: Bearer <device_token>`, `X-Ed22-Signature: sha256=<HMAC(device_token, body)>` and `X-Ed22-Content-SHA256`. A batch only counts as uploaded after a 2xx response. Until then, messages are kept and retried, and nothing is skipped.

> The endpoint's authentication and expected formats weren't specified. These schemas are a proposal. Adjust `core/Messages.kt` and `core/Net.kt` to match the server.

### Why picture and video files aren't uploaded

Message text is reported in full. Pictures and videos are reported as metadata only:

- type and size
- SHA-256 hash
- perceptual hash
- model scores
- what action was taken

The files themselves are never uploaded.

Text messaging is where students most often exchange explicit photos of themselves. Uploading every attachment would mean Ed22's servers collect sexual images of minors. In the US, receiving or storing those images is a serious federal crime (18 U.S.C. §§ 2252, 2252A), and schools and staff are not exempt. The hashes let Ed22 recognize the same image across devices and match it against known-image lists, without anyone holding the image.

If staff need to see an image, the original stays on the phone. Handling it, including reporting to NCMEC's CyberTipline, should follow a procedure set by legal counsel.

### Sign-in codes

Messages that look like verification codes ("Your code is 482913") have the code replaced with `[code]` before they're logged or reported. Without this, anyone with access to the reports could sign in to students' accounts. You can turn it off with `redact_codes: false`, but that's not recommended.

---

## MDM setup

1. **Install 22Text** as a required app on fully managed (device-owner) phones. These need SIM cards; devices without telephony can't install it.
2. **Make it the default SMS app** with your MDM's "default SMS app" policy (`DevicePolicyManager.setDefaultSmsApplication`). Otherwise the student has to tap **Make default** once.
3. **Disable other messaging apps:** Google Messages, Samsung Messages and carrier messaging apps. This also prevents unmonitored RCS.
4. **Grant permissions automatically:** SMS, Phone, Contacts and Notifications.
5. **Block uninstalling and clearing app data** for 22Text, and **block installing unknown apps.**
6. **Set the managed configuration.** At minimum set `device_token`, `device_id`, `school_id` and `student_id`. All options are in `app/src/main/res/xml/app_restrictions.xml`.

The app records `default_sms_lost` or `default_sms_granted` whenever its default-app status changes, and includes `isDefaultSmsApp` in each daily summary.

## Testing checklist (on real phones, on each carrier)

- SMS: send and receive, a long message (multipart), and emoji
- MMS: receive a picture, send a picture (including a large photo that has to be compressed), group MMS with three or more people
- Phones with two SIMs: switching SIMs
- Declining a call with "Reply with message"
- A notification reply
- An explicit test image is hidden when received and blocked when sent
- 911 test text: **coordinate with your local emergency dispatch center first, or use your carrier's test procedure**
- A verification-code text is redacted in the report
- Airplane mode, then back online: queued messages upload
- The endpoint receives batches and daily summaries

## Project layout

```
app/src/main/java/org/ed22/text22/
  core/                      pure Kotlin, unit-tested on a plain JVM
    MmsPdu.kt                MMS PDU encoder/decoder (send-req, notification-ind, retrieve-conf, notifyresp-ind)
    Messages.kt              message records, phone normalisation, code redaction, report payloads
    Net.kt                   signing, message uploader, daily reporter
    SecureLog.kt, ImageFilter.kt, Json.kt   shared with 22Web
  Ed22TextApp.kt             startup, log, scheduling, default-app tracking
  Receivers.kt               SMS/MMS receive, send results, MMS download, notification reply, call-decline replies
  Sender.kt                  sending SMS/MMS, carrier size limits, image compression
  MessageStore.kt            Android's system message store (reading and writing)
  Recorder.kt                logging every message; on-device picture/video checks
  ConversationListActivity.kt, ThreadActivity.kt   the UI
  Notifier.kt                notifications with reply; contact names
  Workers.kt                 uploads, daily report, MMS download retries
```

## Known limitations

- **No RCS** (see above).
- **Messages from before installation** are shown, but only new messages are reported.
- **If another app becomes the default**, new texts go to that app and aren't reported. This shows up in the daily summary. MDM step 2 prevents it.
- **One attachment per outgoing message.** Received messages can have several, but only the first is shown in the conversation; all of them are checked and reported.
- **Students can't delete conversations in 22Text.** This is deliberate, and the log keeps everything regardless.
- **Group MMS** relies on the phone reporting its own number. If the carrier doesn't provide it, a group conversation may list the student's own number as a member.

## Status

- **Core:** 16 unit tests pass (MMS PDU, direct uploads, daily summary, code redaction, tamper-evident log, and the kiosk day hand-off).
- **Android layer:** compiles, and a debug APK builds. It hasn't run on a phone yet. The original code had never been compiled; the first build turned up one bug (the argument order of `MessageRecord`), which is now fixed.
- **Kiosk side:** the generic bridge, and making 22 Text the default SMS app, are in ed22-kiosk PR #29 (not merged). 22 Text's release cert (`1f2cdf9b…4cda`, alias `ed22text`) is pinned there.
