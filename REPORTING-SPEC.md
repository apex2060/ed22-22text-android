# 22 Text reporting contract (draft for Little Explorer). Ryan t649u: "adapted and integrated in similar fashion to the '22 Web'. In reporting - coordinate reporting with Little Explorer"

Status: **draft, revision 4.**

- Revision 2 applied Little Explorer's review (`/workspace/ed22/text22/spec-review.md`, items 1-7).
- Revision 3 applied Ryan's answers on the 22 Text card (t650s3055): full message text, contact names, the kiosk makes 22 Text the default SMS app and disables the stock SMS app, publishing set up.
- **Revision 4 applies Little Explorer's per-message delta** (`/workspace/ed22/text22/spec-change-per-message.md`) for Ryan's Nov 29 changes (t653u, t654u):
  - each text's contact, text and picture references live in **their own doc, readable only by the student's createdBy parent**;
  - one **day row** per child per day with totals and flags (what was questionable, with a reference), **team-visible like all other activity**, with no names, numbers or text.
- The app lives in the private repo `apex2060/ed22-22text-android` (PR #1, draft); the kiosk side is ed22-kiosk PR #29 (draft). Both implement exactly this.
- The release key exists (alias `ed22text`, cert SHA-256 `1f2cdf9bd14d4e3a0c72521f13d9b4d2d64e7e09aced682987f43b1381474cda`), and that cert is pinned in PR #29.
- **Shipped Nov 29 (Ryan t659u):** kiosk build-195 (PR #29) and 22 Text 1.0.4 (build-4). Still pending: deploying the `private/` rule (section 4, with Little Explorer) and the `messages`.`expireAt` TTL policy.
- **Rename (t648u):** the app shows as **Messages**. New day rows get `title:'Messages'` (kiosk); rows already written keep `'22 Text'`, since base fields are only set when a doc is new. Paths, package and itemId are unchanged.

App: **Messages** (named 22 Text until Ryan's rename, t648u), package `org.ed22.text22`, an SMS/MMS app (the default SMS app on the phone). It has no login. The Little Explorer kiosk supplies the active `studentId` (never childId) and writes the data as its signed-in account.

## 1. Paths

| What | Path | Who can read and write |
|---|---|---|
| Day row (overview) | `students/{sid}/team/portfolio/activity/22text:{YYYY-MM-DD}` | the student's team, the same as all activity (no rules change) |
| One message | `students/{sid}/private/22text/messages/{msgId}` | **only the student's createdBy parent** (the general rule in section 4) |

- `msgId` = `{installId}_{logSeq}`, so a resend overwrites the same doc (idempotent). `installId` = `22text-<20 hex>`, random per on-device log chain.
- The doc `students/{sid}/private/22text` itself is never written. It's only the parent of `messages`.
- A flag's `ref` is relative to `students/{sid}`: `private/22text/messages/{msgId}`.
- Only the kiosk writes both, in v1 (generic bridge `content://org.ed22.kiosk.apps`, `putDay`). No server endpoint writes them. The web side never re-rolls.
- One day row per child per local day (the phone's zone, the same as 22 Web); one entry per 22 Text install under `installs.{installId}`.

## 2. The day row: no names, numbers or text

Written in ONE Firestore transaction (read the whole doc, then set with merge). If the doc is new, these base fields:

```
{v:1, studentId, kind:'progress', source:{addon:'22text', ref:{date, toolId:'app:org.ed22.text22'}},
 planId:null, title:'Messages', subject:null, tags:[], at, by:<kiosk uid>, byRole:'system', href:null, date}
```

On EVERY write: `dedupeKey: 'tool:app:org.ed22.text22:{date}'`, `source`, `summary` + `metrics` rebuilt from the WHOLE doc with section 3, `at` (the later of the stored value and the newest message), `updatedOn` (server time), and:

```js
installs.{installId} = {
  platform: 'android', appVersion: '1.0.N',
  metrics: { messages, received, sent, sms, mms, failed, blocked, hidden, reported, flagged, emergency },   // numbers, full-day counts
  flags: [ { msgId, at: ISO, kind: 'text'|'picture', why, ref: 'private/22text/messages/{msgId}' } ],     // newest first, max 200
  updatedAt                                                                                              // server time, added by the kiosk
}
```

- `why` is a category only, never text:
  - pictures: `hidden` (received, explicit, hidden on the phone), `send_blocked` (the child was stopped from sending it) or `reported` (questionable, shown but flagged); one flag per message per category
  - texts: `emergency`
  - Any other category needs a spec update first. The view shows unknown ones as "Questionable text" or "Questionable picture".
- `metrics.deletedByChild` (only present when > 0) = messages of that day the child deleted from the Messages screen (long-press, confirm). It's a count only, never a flag and never part of the summary; the message itself stays on the phone, in the log and in the parent's message doc.
- `metrics.flagged` = the number of flags for the day (texts and pictures that need review), counted in full even past the 200 kept. `hidden` counts `hidden` and `send_blocked` pictures; `reported` counts reported ones; `blocked` = messages whose status is `send_blocked`.
- The kiosk writes only `platform`, `appVersion`, `metrics` (numbers only) and well-formed `flags` (msgId from this install, `ref` = the private path for that msgId, `why` matching `[a-z_]{1,32}`); anything else an app sends is dropped, so no contact names, numbers or text can reach the team, including `summary`.
- Gone from the day row since revision 3: `top`, `contacts`, `messages`, `messagesTruncated`, and the oldest-message trimming.
- Field names avoid `seconds` (Fire.clean).

## 3. Summary / metrics rule (kiosk `AppBridgePlan.roll`; any future server writer must match it)

```js
roll = e=>{
  let I = Object.values(e.installs || {}).filter(v=>v && typeof v == 'object'), sums = {};
  I.forEach(i=>Object.entries(i.metrics || {}).forEach(([k, v])=>{ if(typeof v == 'number') sums[k] = (sums[k] || 0) + v; }));
  let seg = (k, one, many)=>sums[k] ? `${sums[k]} ${sums[k] == 1 ? one : many}` : null;
  return {summary: [seg('received', 'received', 'received'), seg('sent', 'sent', 'sent'), seg('flagged', 'needs review', 'need review')].filter(Boolean).join(' · ') || null,
    metrics: Object.assign({}, sums, {count: sums.messages || 0})};
}
```

- Example: `12 received · 8 sent · 2 need review`. With nothing at all, `summary: null`.
- `metrics` = every numeric key of `installs.*.metrics` summed, plus `count` = `messages`. No names: a stray `top` is ignored.
- **Golden vectors** (input doc → `{summary, metrics}`): `/workspace/ed22/text22/tests/roll-vectors.per-message.json`, copied byte-for-byte to ed22-kiosk `app/src/test/resources/app-bridge-roll-vectors.json` (run by `AppBridgePlanTest.rollMatchesSharedGoldenVectors`).
  - `node /workspace/ed22/text22/tests/roll.test.js` runs THIS section's JS block, read from this file, against them, and checks the kiosk copy is identical.
  - Any change to the segments must update the spec, the kiosk and both vector copies together.

## 4. The message docs (createdBy parent only)

Built by 22 Text; the kiosk adds `by` (its uid), `updatedOn` (server time) and `expireAt`, and turns `at` into a Timestamp. Each is a full replace, so a status change rewrites the doc.

```js
{ v: 1, studentId, date: 'YYYY-MM-DD', at: Timestamp, installId, logSeq,
  dir: 'in'|'out', contact: { name: 'Mom'|null, number: '+1555…' }, others: ['+1555…'],   // others: the other numbers of a group text, else []
  text: '…' (max 2,000 characters; sign-in codes already [code]), textTruncated: bool, codesRedacted: bool,
  status: 'received'|'queued'|'sent'|'delivered'|'failed'|'send_blocked', emergency: bool,
  attachments: [ { type: 'image/jpeg', size: 123456, dHash, explicit, suggestive, action: 'hidden'|'send_blocked'|'reported'|null, ref } ],
  by, updatedOn,                       // added by the kiosk
  expireAt: Timestamp }                // added by the kiosk: at + 45 days
```

- **Expiry (Ryan, Nov 29: "And yes, expire in 45 days"):** the kiosk writes `expireAt` = the message's `at` + 45 days (exact to the millisecond) on every message doc, as a Firestore Timestamp. An `expireAt` sent by the app is ignored. A resend (status change) recomputes the same value, since `at` doesn't change. Day rows never get `expireAt` and don't expire.
  - Deletion needs a Firestore TTL policy on the `messages` collection group, field `expireAt` (set up by Grok Bot, not by the kiosk). TTL deletes usually happen within about a day after `expireAt`, not at the exact moment.

- `hiddenAt` (ISO time string, only on a message the child deleted from the Messages screen): when they did it. The kiosk's `messageKeys` must list it, or it is dropped. A message deleted on a later day is still reported on its own day (within the 14-day lookback).
- `contact` is the sender for incoming texts and the first recipient for outgoing ones. `name` comes from the child's phone contacts (Ryan: names are sent), else null.
- `status` is the latest known status (later `message_status` events are folded in by provider URI).
- `attachments` lists **every** picture and video as metadata. `explicit` = porn + hentai and `suggestive` = sexy (0-1, 3 decimals), the pair 22 Web shows. No SHA-256, no raw scores.
  - `ref` is an opaque on-phone id, `mms-part:{logSeq}.{index}` (the log record and the part's position in it). It's never a URL and never fetched.
- **No pixels or files ever.** The bridge refuses (`denied`, reason `pixels`) any wire containing `data:<type>/`, `blob:` or `;base64,`, messages included, for every bridge app. So 22 Text neutralises those strings in user text and contact names first (`data:image/` → `data :image/`, `blob:` → `blob :`, `;base64,` → `; base64,`).
- Text: Ryan asked for full message text; this delta caps one doc's `text` at 2,000 characters (`textTruncated: true` past that, never splitting a character). Normal SMS/MMS text is far below it.

**Rule** (Grok Bot, `/workspace/ed22/text22/firestore-rules-private.diff`; **not deployed**, pending Ryan's approval with Little Explorer):

```diff
 			match /{role}/{document=**} {
-				allow read, write: if studentTeamRole(studentId, role);
+				allow read, write: if role != "private" && studentTeamRole(studentId, role);
+			}
+			// Parent-only student data: only the parent who created the student (students/{studentId}.createdBy), for every doc under private/.
+			// The team wildcard above skips "private", so no team role can open it.
+			match /private/{document=**} {
+				allow read, write: if request.auth != null
+					&& get(/databases/$(database)/documents/students/$(studentId)).data.createdBy == request.auth.uid;
 			}
```

## 5. The kiosk (PR #29) and the wire

- **putDay wire:** `{at, installId, entry: {platform, appVersion, metrics, flags}, messages: [message docs, new or changed since the last ok]}`.
  - At most **400 messages** per putDay (Firestore allows 500 writes per batch). 22 Text sends the rest in further calls.
  - Wire cap: **700,000 UTF-8 bytes** (`denied` `too_large`, never retried). 22 Text chunks at about 600,000 bytes.
  - Merged day row cap: **800,000 UTF-8 bytes**, checked inside the transaction (`denied` `too_large`). With 200 flags per install (~150 bytes each) a row is a few KB per install, so this only catches a broken doc.
  - Each message must carry this `studentId`, `date` and `installId` and a whole `logSeq`, else `denied` `bad_doc`. Only the keys above are kept.
- **Write order:**
  1. The day-row transaction: read, merge `installs.{installId}` (entry + `updatedAt`), roll, set.
  2. Then one batch that `set`s each `students/{sid}/private/22text/messages/{msgId}` (full replace).
  - The day row goes first so counts and flags still reach the team when the message write is refused.
- **Answers:**

| Answer | Meaning | 22 Text does |
|---|---|---|
| `ok` | day row and messages written | marks them sent; resends only what changes later |
| `denied` `not_creator` | day row written, **message batch refused** | holds those messages; retries them **once a day** while the day is in the 14-day lookback; no WorkManager retry loop |
| `denied` `permission_denied` | day row refused (the device's parent isn't on the child's team) | drops that day, never retried |
| `denied` `too_large` / `bad_doc` / `pixels` / `not_this_child` / ... | refused as sent | drops that day, never retried |
| `error` (`offline`, `write_failed`, no answer) | nothing final | retried next run, at most 20 times for the same content |

- **Until the `private/` rule is deployed, every message batch is refused** (the team wildcard has no `private` role), so the kiosk answers `not_creator`: the day rows reach the team, and the messages wait on the phone and are retried daily. Once the rule is live (and the device's parent is the createdBy parent), the next daily retry sends the held messages from the last 14 days.
- **Who can write messages: only the student's createdBy parent.** The kiosk signs in through explorerAuth as **the parent who set up the device**.
  - If that parent didn't create the student (a co-parent's device, or a device set up by another account), every message write is refused. The day row is written, but **that child's texts never reach Ed22**. They stay in 22 Text's local log for 183 days.
  - Today Ethan's devices (`exp_RArKRJlt…_*`) belong to his createdBy parent, so they would pass. The two devices under the `8Xo3VgWr…` account would be refused for Ethan.
- **Day row refused:** if the device's parent isn't on the child's team at all, the day row fails with `permission_denied`; that day is not reported (also kept in the local log for 183 days).
- **Default SMS app:** when 22 Text is installed AND verified (package `org.ed22.text22` signed with the pinned cert above), the kiosk (device owner) makes it the default SMS app. Only after Android confirms 22 Text holds the role does it hide (disable) the stock SMS apps: Google Messages, Samsung Messages, AOSP Messaging/MMS and other known stock apps, plus whatever app held the role before. If 22 Text is missing, unverified or the role change fails, nothing is hidden and anything the kiosk hid earlier is shown again, so the phone can always text. Reported as `status.sms`.

**Cadence:** a putDay at most every **15 minutes** (WorkManager periodic job), only when the day row or a message changed; plus **right away** for a flagged picture or an emergency text, and when the kiosk reports a different child.

## 6. Ed22 side (Little Explorer)

- **No child.js change.** `activity.merge` keeps the stored day row and drops the derived App-tool row with the same `dedupeKey`; `openActivity` resolves `source.ref.toolId` to the child's 22 Text App card (`text22`, from `content/apps` `itemId`), then `text22.js openActivity`. The Activity line shows messages, not minutes.
- **View** (`text22.js` + `text22.dialog`, read-only, no listener):
  - **Everyone on the team:** one get of the day row: summary, totals, and flags as categories with times.
  - **The createdBy parent only** (`kid.createdBy == user.uid`, the same test as the rule): one query, `private/22text/messages where date == {date}` (single-field index), grouped into contacts with counts; a contact's texts show only after tapping it. "Open" on a flag gets its message by `ref`.
  - Everyone else: "Only the parent who added {child} can see who they texted and what was said." No query is made.
  - Pictures are never shown or fetched; chips show the category plus explicit and suggestive percentages.

## 7. Decisions and open questions

Decided by Ryan:

- Full message text goes to Ed22 (t650s3055); this revision stores up to 2,000 characters per message doc, per the delta.
- Contact names are sent, not numbers only (t650s3055); they are only in the message docs.
- The kiosk makes 22 Text the default SMS app and disables the stock SMS app(s) (t650s3055).
- Publishing is set up: private repo, release key, CI (t650s3055).
- Details are createdBy-parent-only; the day row is team-visible like other activity (t653u, t654u).
- Message docs expire 45 days after the message (Nov 29: "And yes, expire in 45 days").

Still open:

1. **Deploy the `private/` rule** (section 4), pending Ryan's approval with Little Explorer. Until then message docs are held on the phone (section 5).
2. **Retention:** message docs carry `expireAt` (`at` + 45 days, Ryan) and are deleted once the TTL policy on `messages`.`expireAt` is in place (Grok Bot). Day rows don't expire, so a day row's flags can point to messages that are gone after 45 days; the view should say "no longer kept" for those.
3. **Text categories:** only `emergency` exists for texts. A text classifier ("questionable text") would add `why` values.
4. **Group texts** are grouped under `contact` and marked "group text"; v1 doesn't show `others`.
