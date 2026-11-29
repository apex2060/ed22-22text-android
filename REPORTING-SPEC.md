# 22 Text reporting contract (draft for Little Explorer). Ryan t649u: "adapted and integrated in similar fashion to the '22 Web'. In reporting - coordinate reporting with Little Explorer"

Status: **draft**. The app side (22 Text 1.0, local build) and the kiosk side (ed22-kiosk PR #29, not merged) implement exactly this. Nothing is live yet.

App: **22 Text**, package `org.ed22.text22`, an SMS/MMS app (the default SMS app on the phone). It has no login. The Little Explorer kiosk supplies the active `studentId` (never childId) and writes the data as its signed-in account.

## 1. The doc

`students/{studentId}/team/portfolio/activity/22text:{YYYY-MM-DD}`

- ONE doc per child per local day (the phone's zone, the same as 22 Web).
- One entry per 22 Text install under `installs.{installId}`. `installId` = `22text-<20 hex>`, random per on-device log chain.
- Only the kiosk writes it today (generic bridge `content://org.ed22.kiosk.apps`, `putDay`). No server endpoint writes this doc yet.

### Written in ONE Firestore transaction (read the whole doc, then set with merge)

If the doc is new, these base fields:

```
{v:1, studentId, kind:'progress', source:{addon:'22text', ref:{date, toolId:'app:org.ed22.text22'}},
 planId:null, title:'22Text', subject:null, tags:[], at, by:<kiosk uid>, byRole:'system', href:null, date}
```

On EVERY write, also:

- `dedupeKey: 'tool:app:org.ed22.text22:{date}'`
- `source: {addon:'22text', ref:{date, toolId:'app:org.ed22.text22'}}`
- `installs.{installId}`: the entry below, plus `updatedAt` (server time)
- `summary` + `metrics`, rebuilt from the WHOLE doc (every install) with the rule in section 3
- `at` (the later of the stored value and the newest message), `updatedOn` (server time)

### `installs.{installId}` (built by 22 Text, stored as sent)

```js
{
  platform: 'android', appVersion: '1.0.N',
  metrics: { messages, received, sent, sms, mms, failed, blocked, hidden, reported, flagged, emergency },
  top: [ {label, n} ],                      // contacts by message count, label = contact name, else the number (max 50)
  contacts: [ {address, name|null, received, sent} ],   // max 50, most messages first
  messages: [                               // newest first, max 500 (cut further so the entry stays < 600k chars)
    { at: ISO, logSeq, direction: 'in'|'out', transport: 'sms'|'mms',
      from: '+1555…'|null, to: ['+1555…'], names: {'+1555…': 'Mom'},
      body: '…' (max 2000 chars), bodyTruncated: bool,
      status: 'received'|'queued'|'sent'|'delivered'|'failed'|'send_blocked',
      emergency: bool, codesRedacted: bool,
      attachments: [ {contentType, sizeBytes, sha256, dHash, scores:{drawings,hentai,neutral,porn,sexy}, action} ] }
  ],
  messagesTruncated: bool
}
```

- `status` is the latest known status (later `message_status` events are folded in by provider URI).
- `attachments[].action`:
  - `hidden`: received, explicit, hidden on the phone
  - `send_blocked`: the child was stopped from sending it
  - `reported`: questionable, shown but flagged
  - `null`: nothing found
- **No pixels or files ever.** Attachments are metadata only (the same reasoning as 22 Web's filterCheck).
- Sign-in codes are replaced with `[code]` before logging (`codesRedacted: true`).
- `metrics.flagged` = `hidden` + `reported`. `hidden` counts both `hidden` and `send_blocked` attachments. `blocked` = messages whose status is `send_blocked`.
- Field names avoid `seconds` (Fire.clean).

## 2. The kiosk bridge (for reference)

- `status` → `{signedIn, studentId}`.
- `putDay {studentId, date, doc}`, where doc = `{"at": ISO, "installId": "...", "entry": {…}}`, → `{result: ok|denied|error, reason}`.
- Refused unless the caller is a package in `AppBridgePlan.TOOLS` signed with its pinned cert.
- `studentId` must be the active child or one the kiosk counted that day.
- The date must be within 15 days back or 1 day ahead.
- Wire size limit: 900k chars.
- `denied` is never retried. `error` (offline, not signed in, write failed) is retried by 22 Text.

## 3. Summary / metrics rule (kiosk `AppBridgePlan.roll`; any server writer must match it)

```js
roll = e=>{
  let I = Object.values(e.installs || {}).filter(v=>v && typeof v == 'object'), sums = {}, top = {};
  I.forEach(i=>{
    Object.entries(i.metrics || {}).forEach(([k, v])=>{ if(typeof v == 'number') sums[k] = (sums[k] || 0) + v; });
    Array.from(i.top || []).forEach(x=>{ let l = String((x && x.label) || '').trim(); if(l) top[l] = (top[l] || 0) + (Number(x.n) || 0); });
  });
  let t = Object.entries(top).sort((a, b)=>b[1] - a[1] || (a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0)).slice(0, 3).map(x=>x[0]);
  let seg = (k, one, many)=>sums[k] ? `${sums[k]} ${sums[k] == 1 ? one : many}` : null;
  return {summary: [seg('received', 'received', 'received'), seg('sent', 'sent', 'sent'), t.length && `Top: ${t.join(', ')}`,
      seg('flagged', 'picture flagged', 'pictures flagged')].filter(Boolean).join(' · ') || null,
    metrics: Object.assign({}, sums, {count: sums.messages || 0})};
}
```

- Example: `12 received · 8 sent · Top: Mom, Sam, +15551234567 · 1 picture flagged`. With nothing at all, `summary: null`.
- `metrics` = every numeric key of `installs.*.metrics` summed, plus `count` = `messages`.
- Top-label ties sort by plain code-unit order (the kiosk uses Kotlin `compareTo`, not `localeCompare`).

## 4. What Little Explorer would need to build

- **child.js**
  - `activity.merge` already drops a derived App-tool row with the same `dedupeKey` (`tool:app:org.ed22.text22:{date}`), as it does for 22 Web.
  - `openActivity` on `source.ref.toolId 'app:org.ed22.text22'` → a 22 Text App card → a library feature (suggested id `text22`) whose `openActivity` shows the day.
- **Parent day view** (suggested):
  - contacts list (name/number, in/out counts);
  - conversation-style message list grouped by contact (newest first);
  - flagged pictures as "picture hidden / blocked / flagged" chips with scores, never images;
  - emergency texts marked.
- **Firestore rules:** message text is sensitive. Only the student's parents/guardians should read `22text:*` docs, and only the kiosk account and the server should write them.
- **Optional server endpoint** (not built, not needed for v1): a `cloud/textFlag`-style alert for hidden/blocked pictures, if parents should get a push instead of seeing it in the day view. It would mirror filterCheck (metadata only, `X-Ed22-Device`, kiosk JWT), own a `flags.*` map in this doc, and use the same roll.

## 5. Open questions for Ryan / Little Explorer

1. **Message text in Firestore.** v1 stores full bodies (max 2000 chars each, max 500 messages per install per day, inside the 1 MiB doc). Is that wanted, or should parents see only contacts and counts? For heavy texters, should messages move to a subcollection (`…/22text:{date}/messages/{logSeq}`) instead of the day doc?
2. **Phones vs tablets.** 22 Text needs a SIM and must be the default SMS app. Does Little Explorer run on these phones? If so, should the kiosk (device owner) set 22 Text as the default SMS app automatically (`DevicePolicyManager.setDefaultSmsApplication`) and disable Google/Samsung Messages?
3. **Contact names.** v1 sends names from the phone's contacts. Should it send numbers only?
4. **Flags.** Is in-doc enough, or does Little Explorer want the server alert endpoint (section 4)?
5. **Messages with no child signed in.** They stay on the phone and are never reported. Should they be attributed to the next child who signs in, or keep this behaviour (the same as 22 Web)?
6. **Doc title.** `'22Text'` follows 22 Web's `'22Web'`. Change it if the App card should read "22 Text".
