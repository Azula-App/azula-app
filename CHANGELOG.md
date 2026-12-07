# Changelog

<!--
  ONLY WHAT A USER CAN OBSERVE. An entry earns its place if a user could notice
  its absence. Dependency bumps, refactors, DI rewiring, module moves, tests, CI,
  and spec/doc changes do not belong here in any form.

  Two tiers per version, both written in the SAME COMMIT as the change:

    ### Store notes   one fenced block, sent to Google Play, TestFlight, and the
                      App Store VERBATIM -- no rendering, no stripping, no
                      truncation. Type the bullet you want to ship. Must stay
                      under 500 bytes, which is Google Play's limit and the
                      smallest of the three. Re-word it as entries accumulate.

    ### Added / Changed / Deprecated / Removed / Fixed / Security
                      the full record, with as much detail as an entry deserves.
                      Not size-constrained -- the store block is the summary, so
                      the pressure to be brief lands there, not here.

  Adding an entry means revising the store block too, so it still describes the
  release as it now stands. Cutting a release fails if either tier is empty.

  Sections are promoted from [Unreleased] to [X.Y.Z] by .github/scripts/
  promote_changelog.sh when release.yml cuts a tag; do not rename them by hand.

  Versions before 0.0.8 were tagged before this file existed. Their entries were
  reconstructed from the commit range and are best-effort, not a contemporaneous
  record.
-->

## [Unreleased]

### Store notes

```text
```

## [0.0.12] - 2026-12-07

### Store notes

```text
- Hosting compute on your phone no longer keeps it awake while nothing runs, so an idle host uses much less battery. It still answers cloud sessions while the phone sleeps.
- azula uses much less data while idle. It no longer reconnects to every relay server every 20 to 30 seconds.
- A server a job starts on your phone's host (say a dev server on port 8080) now opens at localhost:8080 on the phone, with Open and Close in a notification.
```

### Added

- Job ports open on the phone. While the phone hosts compute, a server that a
  job starts in the VM on port 1024 or higher (`python3 -m http.server 8080`,
  a dev server) also opens at the same port on the phone's `localhost`, within
  a few seconds, so a URL the server prints works in the phone's browser. Each
  open port has a low-importance "Guest ports" notification, grouped with the
  hosting one, showing the command and job; **Open** shows the page and
  **Close** closes the port on the phone until that server stops and starts
  again. If another app already holds the port on the phone, the notification
  says so and has no **Open**. Ports are reachable from the phone only, never
  from the network. "Open job ports on this phone" in the hosting screen
  turns it off (on by default) and closes every open port at once. Needs the
  guest's updated worker, which an existing VM installs at its next boot.

### Changed

- An idle compute host lets the phone sleep. Hosting used to hold the phone
  awake the whole time: on a Pixel 10a an idle host drew 53.7 mA, against
  32.8 mA with hosting off. The phone now stays awake only while the VM
  starts, while a cloud session runs a command or moves files, while a
  detached job runs, and for a minute after. A sleeping phone still answers:
  the network wakes it, and the first command after a sleep answers in about
  a second.

### Fixed

- azula uses much less data while idle, in the app and in the phone's compute
  host. iroh 1.5.0 reconnected to every relay server on each 20 to 26 s
  network check instead of reusing the connections it keeps open
  (n0-computer/iroh#4715), about 2.5 KB/s per endpoint. Both now carry a
  patched iroh (iroh-kmp 0.2.4, azula-cli 0.4.5). On a Pixel 10a hosting
  compute with the phone awake, the app's idle traffic fell from 8.96 to 2.25
  packets/s (5.7 to 0.8 KB/s).

## [0.0.11] - 2026-11-29

### Store notes

```text
- Hosting compute on your phone keeps the phone responsive during big builds: the VM gets less memory by default and uses half the cores.
- Stop in the hosting notification works even when the phone is busy.
- The VM repairs disk errors at startup instead of starting read-only.
```

### Fixed

- Hosting compute on an 8 GB phone no longer starves it. The VM's memory stays
  on the phone while it runs, and at half of RAM (3.5 GB on a Pixel 10a)
  Android killed apps, the host stopped answering, and the VM died. The
  default is now the smaller of half of RAM and RAM minus 4.5 GB (2.5 GB on a
  Pixel 10a, which builds as fast), and "advanced" allows up to RAM minus
  4 GB instead of 1.5 times the default. A larger setting saved by an earlier
  version is brought down to the new limit.
- The VM keeps half the phone's cores online (four on a Pixel 10a), leaving
  the rest to the phone. A build at the default parallelism took as long.
- Stop (in the notification or the app) stops the VM at once, instead of
  waiting behind other host work, which under memory pressure took minutes.
- The VM repairs the disk errors its startup check finds, instead of starting
  with a read-only disk on which jobs and the tools install failed.
- Android no longer flags the app as incompatible with 16 KB memory pages:
  the VM host library (from azula-cli 0.4.4) is now 16 KB-aligned.

## [0.0.10] - 2026-11-29

### Store notes

```text
• On Android, your phone can now host a Linux VM for your cloud coding sessions. Set it up in Settings under "host compute on this phone". It needs Android 14 or newer, a phone with Android's virtualization framework, 6 GB of memory and 20 GB free. Tested on Pixel 8, 9, 10a and 11.
```

### Added

- **Host compute on this phone (Android).** A new entry in Settings sets up a Linux VM on the
  phone that a cloud coding session can run commands in, through `azula compute`.
  - Setup downloads a Debian image (about 300 MB), asks for a one-time Wireless debugging pairing,
    and takes about two to three minutes. The VM's tools (git, gcc, make and file) are ready when
    it says "hosting · running".
  - "connect a cloud session" makes an access token that expires when you choose and can be
    revoked at any time.
  - Needs Android 14 or newer, a phone whose Android virtualization framework can run unprotected
    VMs, 6 GB of memory and 20 GB of free storage. Tested on Pixel 8, 9, 10a and 11. Other phones
    say why they can't host.

## [0.0.9] - 2026-11-22

### Store notes

```text
• Tapping a message notification now opens its conversation on iPhone and iPad, and on Android tablets and sideways phones.
• On Android, rotating the screen no longer jumps back to a notification you tapped earlier or reopens the share picker you closed.
• azula reconnects more reliably when your device switches networks, such as from Wi-Fi to mobile data.
```

### Fixed

- On iPhone and iPad, tapping a message notification now opens its
  conversation, as it does on Android. Before, it only opened the app wherever
  you had left it. A notification for a conversation you've since deleted just
  opens the app. Tapping a "Connection requests" notification now also opens
  the requests inbox when an iPad is showing the wide layout with the sidebar;
  before, only the narrow layout followed it.
- On Android, tapping a notification while azula is showing its wide layout
  with the sidebar, on a tablet or a phone held sideways, now opens that
  conversation or the requests inbox. Before, only the narrow layout followed
  the tap, so nothing visibly changed. A message notification that starts azula
  from scratch now also marks its conversation read on your other devices,
  which it skipped before because the tap was handled before your conversations
  had loaded.
- On Android, rotating the screen no longer repeats whatever last opened
  azula. The same goes for anything else that makes Android rebuild azula's
  window, such as switching dark mode or resizing it in split screen. Before,
  each rotation did the following, however long ago that last thing happened:
  - After you tapped a notification, it took you back to that conversation or
    to the requests inbox, even if you'd moved elsewhere since.
  - After you shared into azula from another app, the "Share to…" picker came
    back after you had closed it.
  - An invite or connect link you had opened was processed again.

  The same thing happened in two more cases. One was reopening azula after
  Android had closed it in the background to free memory. The other was
  reopening it from the recent-apps screen after a restart.
- azula reconnects more reliably when your device changes networks, such as
  moving from Wi-Fi to mobile data or onto a different Wi-Fi network. It now
  picks up its new network addresses when the network changes, instead of
  continuing to offer your other devices the old ones, so they can reach it
  directly again. Its connection through the relay also recovers more
  dependably after it drops.

## [0.0.8] - 2026-10-15

### Store notes

```text
• Restoring an identity can now fill your recovery phrase from your password manager.
• Peers without a valid invite are now turned away instead of landing in your inbox as "unverified".
• Share links from before invites no longer open — ask the sender for a current invite.
• Agent sessions now reconnect on their own when the link drops or you return to them.
• On iPhone and iPad, reopening azula now syncs your linked devices right away.
• You can now select and copy message text.
```

### Added

- Message text in a conversation can now be selected and copied. Press and hold
  a word in any chat bubble (yours, a peer's, or an agent's) to select it, drag
  the handles to extend the selection, and use the system toolbar to copy it; on
  desktop, drag with the mouse. Selection works across the paragraphs, lists,
  and code blocks of a single message and includes an attachment's caption, but
  does not cross from one message into the next. Tapping an attachment, or
  scrolling the conversation, behaves as before.

- The restore step can fill your 24-word recovery phrase from the device's
  password manager instead of making you retype it. On Android it asks
  Credential Manager; on iOS the phrase field is a real native one, so AutoFill
  offers a saved phrase the way it does anywhere else. If nothing is saved, the
  affordance tells you so rather than doing nothing, and typing or pasting the
  phrase still works exactly as before.

### Changed

- Every connection request in the inbox is now invite-verified. A peer that
  presents no invite, or one that doesn't verify, is dropped at the connection
  rather than held for review — the "unverified" state a request could be in is
  gone, along with the setting that allowed it.

### Removed

- The pre-invite share links (`azula.app/s/…`, `azula.app/connect/…`, and
  `azula://connect?code=…`) are no longer recognized. Pasting or opening one now
  does nothing rather than starting a connection; current invite links
  (`azula.app/i/…`) are unaffected.
- The QR beside your raw ticket now encodes the ticket itself rather than a
  link, since the page that link pointed at is gone. The invite QR above it is
  unchanged and is still the one to share.

### Fixed

- A conversation with a CLI agent session (`azula mcp`, such as Claude Code or
  OpenClaw) no longer stays offline after its connection drops or the session
  restarts. The app now dials the session back itself: when the connection
  drops, when you open the conversation, when the app's network endpoint
  restarts, and when the app returns to the foreground. Before, only
  the session could reconnect, and it often couldn't reach a phone whose app was
  in the background. The session has to present a currently valid certificate
  on every reconnect, so a session whose certificate has expired, or whose
  computer you've removed, is not brought back. Archived sessions aren't redialed
  either. An `azula mcp` started without `--session` gets a new conversation on
  each run, so only a named session's conversation can come back after a
  restart. Terminal sessions still reconnect from the computer's side.
- On iPhone and iPad, returning to azula now syncs with your other linked
  devices and reconnects offline agent sessions right away. iOS never told the
  app it had been in the background, so neither happened on return: linked
  devices waited for the next cold launch, and a session for you to open its
  conversation. Android already did both.
- On iPhone and iPad, azula now knows when it is in the background, which is
  when it raises notifications. Before, it always counted as in the foreground,
  so iOS never showed a notification for a message or a connection request at
  all. The background notifications added in 0.0.7 only ever worked on Android.
  They are still rare on iOS: iOS suspends azula almost as soon as you leave it,
  a suspended app receives nothing, and whatever was sent in the meantime
  arrives when you come back, without a notification. Only something that
  arrives in the moment before azula is suspended can notify, and the first time
  that happens iOS asks for notification permission, possibly over whichever
  app you switched to.

## [0.0.7] - 2026-07-26

### Store notes

```text
• Sessions from a device you haven't accepted yet are now held for approval before they can chat, drive a surface, or open a terminal.
• Conversations are grouped by session, and sessions past their expiry are archived instead of staying active.
• Messages that arrive while azula is in the background now raise a notification, including ones delivered through a relay.
```

### Added

- Sessions from a device you have not accepted are held for admission before
  they can send chat, drive an A2UI surface, or open a terminal session.
- Notifications now fire for messages that arrived while the app was in the
  background, including messages delivered through a relay rather than directly.

### Changed

- Conversations are grouped by session rather than by device, and a session past
  its expiry is archived rather than staying active.
