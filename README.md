# 22Text: Ed22's monitored SMS/MMS app for Android

22Text is a full SMS and MMS messaging app for school-issued Android phones, installed through your MDM. It records every message sent or received, including the message text, and reports it to `https://us.ed22.org/project/me/cloud/security`:

- **Every message, within seconds.** New messages are uploaded shortly after they are sent or received, as soon as the phone is online. A 15-minute background job catches anything missed. Each message's text, sender, recipients, time, SIM, delivery status and attachment details are sent.
- **A daily summary** of each completed day: counts, top contacts, flagged pictures, and log integrity.
- **A tamper-evident local log.** Everything is recorded in the same encrypted, hash-chained, 183-day log used by 22Web, with its key protected by the Android Keystore.

It also protects students:

- **Picture and video checks on the device.** Picture and video messages are checked by the same on-device NSFW model as 22Web. Explicit pictures a student receives are hidden. Explicit pictures a student tries to send are blocked. Both events are reported.
- **Sign-in codes are removed** from message text before it's reported (on by default).
- **Emergency texts are never blocked or held back.** 911, 988 and other emergency numbers always go through, and are marked `emergency: true` in reports.
- **Transparency for students.** A banner on the main screen and a shield button in each conversation explain what is recorded.

There is no RCS. Third-party apps can't use RCS on Android. Disable Google Messages and Samsung Messages through your MDM so all texting goes through 22Text; contacts who use RCS or iMessage then reach these phones over SMS/MMS.

---

## What is reported, and what isn't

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

## Building the APK

The process is the same as 22Web. Push this folder to GitHub and the **Build 22Text for Android** workflow does three things:

- converts the NSFW model,
- runs the unit tests,
- builds `app-release.apk`, which you download from the run's **Artifacts**.

For a local build, run `./build-apk.sh`. That needs JDK 17, the Android SDK, Gradle 8.9 or later, and Python 3.11.

To sign with your district key, add the repository secrets `ED22_KEYSTORE_B64`, `ED22_KEYSTORE_PASSWORD`, `ED22_KEY_ALIAS` and `ED22_KEY_PASSWORD`.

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

The **core** (MMS encoding and decoding, uploads, daily summaries, code redaction, the tamper-evident log) passes 10 unit tests here.

The **Android layer has not been compiled or run.** This workspace has no Android SDK, network or phone, so the first GitHub build and the carrier testing above are its first real tests. Expect a round of fixes, especially for MMS on specific carriers.
