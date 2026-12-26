# Internals

A walkthrough of the Kotlin under `android/src/main/kotlin/dev/aditya/tamper_guard/`,
for anyone who wants to change it. It assumes you can read the README and
know what an accessibility service and a device admin are.

## The pieces and how they connect

```text
Dart                     Kotlin (app process)                      Android
────                     ────────────────────                      ───────
TamperGuard.setRules ──▶ TamperGuardPlugin.onMethodCall
                           └─▶ GuardStore.saveRules (memory + prefs)
                                     ▲ reads on every event
                         GuardService.onAccessibilityEvent  ◀─────  events
                           ├─ Sinks.windows.emit ─────────▶ windowChanges (Dart)
                           ├─ match rules → act(): shield + Back/Home
                           └─ scheduleRead ─▶ reader thread
                                ├─ readTexts   → Sinks.texts     ▶ textChanges
                                └─ readAddress → Sinks.addresses ▶ addressChanges

Settings taps Deactivate ─▶ AdminReceiver.onDisableRequested
                           ├─ GuardService.instance?.act(disableAction, shield)
                           └─ return GuardStore.warning  ───▶ confirm dialog
```

Everything runs in the app's own process. `GuardService`, `AdminReceiver`
and the plugin's channel handler share the same `GuardStore` object, which
is why a rule set from Dart is visible to the service at once. Preferences
are the backup for the next process start.

## `GuardRule.kt`

Two data classes and the matching predicates.

`GuardRule(packages, classNames, classNameSuffixes, viewId, text, action,
shieldMillis)`:

- `needsScan` is true when `viewId` or `text` is set: matching needs the
  window's contents, not just its identity.
- `byClass` is true when either class set is non-empty.
- `matchesWindow(package, className)` is used for window-state-changed
  events. The package must be listed; then either no class is required, or
  the class is in `classNames`, or it ends with one of `classNameSuffixes`.
- `matchesContent(package)` is used for every other event (content changed,
  windows changed, text changed). Class rules return false here on purpose:
  a class is only known on the event that created the window.

Being a `data class` gives structural equality, so two rules with the same
fields are equal. `toJson`/`fromJson` persist rules; `fromMap` reads what
Dart sends over the channel, where `classNames`, `classNameSuffixes`,
`viewId`, `text` and `shieldMillis` may be absent. `optString` returns `""`
for a missing key, hence `.ifEmpty { null }`.

`TextWatch(packageName, viewId)` names a view whose text is streamed.

## `GuardStore.kt`

An `object` (singleton) with seven things: rules, text watches, the watched
browsers, which of those are known to show an address, the admin warning, the
deactivation action, and its shield time. Rules, watches and browsers are cached
in `@Volatile` fields and loaded from SharedPreferences (`tamper_guard`) on
first read; the warning and action are read from preferences each time,
which is rare. `saveX` writes both the cache and the preferences.

Why preferences at all: the service may be started by Android after a
reboot with no Flutter engine alive. It must find its rules without Dart.

## `GuardService.kt`

The accessibility service. Read it in this order.

**Lifecycle.** `onServiceConnected` stores `instance` (a static, so the
receiver and the plugin can reach the live service) and logs. `onDestroy`
removes the shield and clears `instance`.

**`onAccessibilityEvent`.** Every event lands here, on the main thread.

1. Work out the package. A windows-changed event carries none, so the
   active window's package is used instead.
2. For a window-state-changed event, log at debug level and emit the
   `{packageName, className}` map to every Dart listener.
3. If at least `THROTTLE_MILLIS` (250) have passed since the last action,
   find the first rule that matches this event and, if it needs a scan, whose
   `hasMatch` is true. Fire it. One action per event at most, and none while
   the last one is still landing.
4. `scheduleRead` if the package has a text watch or is a watched browser.

**`act(action, shieldMillis)`.** The one place an action happens: record
the time, show the shield if asked, press Back or Home. Public, because
`AdminReceiver` calls it.

**`fire(rule, attempt)`.** Calls `act` on the first attempt; on retries
presses the key again without a new shield. Then, for a rule that needs a
scan, schedules a re-check 150 ms later, up to four times, as long as the
user is still inside one of the rule's packages and the view or text is
still on screen. This is what closes a dialog *and* the screen under it: the
first Back takes the dialog, the next takes the screen.

**`hasMatch`.** Iterates the roots of every window belonging to the rule's
packages (see `roots`) and checks either the view id (with optional text) or
the text anywhere. Each root is released after use.

**`hasViewId`.** `findAccessibilityNodeInfosByViewId` is a native search
and cheap; every returned node is released.

**`hasText`.** A recursive walk with a shared budget of `MAX_NODES` (600),
checking `text` and `contentDescription` on each node. The root is released
by the caller; children fetched here are released here. The budget keeps a
huge screen from stalling the event thread.

**`roots`.** Reads `windows` (every interactive window, needs
`flagRetrieveInteractiveWindows`) and `rootInActiveWindow`, keeps roots
whose package is in the set, and de-duplicates by window id. Both sources
are read because some manufacturers' floating screens are missing from one
of them.

**The shield.** `showShield` adds a full-screen `View` with a 90 %-black
background and a touch listener that returns true (consumes the touch), as
a `TYPE_ACCESSIBILITY_OVERLAY` with `FLAG_NOT_FOCUSABLE`. Focus is refused
so the keyboard and key events are unaffected; touches are still consumed
because that flag only affects key focus. A handler removes it after the
requested time, and a second call while it is up only extends the time.
`removeShield` tolerates the window already being gone.

**`scheduleRead`.** Runs `readScreen` on the reader thread, at once for a new
window and otherwise at most every `READ_INTERVAL_MILLIS` (200) with the last
change always read. A page that scrolls sends dozens of events a second, and
every read is a call into the browser. The thread is separate because a browser
that is closing can take five seconds to answer, which on the main thread would
hold up everything else the app does. Results go back to the main thread, where
Flutter takes events.

**`readTexts`.** For each watch on the active window's package, reads the
first node with that view id and emits `{packageName, viewId, text}` when
the text differs from the last one seen. `resetTexts` clears that memory so
a new listener gets the current values.

**`readAddress`.** Keeps one `AddressReader` per browser and emits
`{packageName, text, pageVisible}` when what it reads has changed.

**`watchBrowsers`.** Sets the service's `packageNames` to the declared ones plus
the watched browsers, on connecting and whenever the list changes. The declared
ones come from the app's XML, because `serviceInfo` returns whatever was set
last. A service that declares none hears every package and is left alone.

**`isEnabled`.** Asks `AccessibilityManager` for the enabled services and
looks for this component. This is preferred to reading the secure setting
directly because it also reflects the global accessibility switch.

**Releasing nodes.** `AccessibilityNodeInfo` and `AccessibilityWindowInfo`
were pooled objects before API 33; forgetting to `recycle()` them exhausts
the pool on Android 10 to 12. The two `release()` extension functions at the
bottom of the file recycle on older versions and do nothing on newer ones.

## `AddressReader.kt`

Finds the address in one browser. The view it was found in last is asked first,
which is one call; only when that fails is the window walked, up to `MAX_NODES`
(400) nodes. The walk skips the page (`android.webkit.WebView`, which is also
what Chromium and Gecko report), invisible nodes, and anything inside a list
unless it can be edited, since some browsers put the whole toolbar in a pager.

A view named like an address bar wins. Any other view with text shaped like an
address counts only beside a page and without such a bar, because "report.pdf" in
a download dialog has that shape too. A Compose toolbar may have only a description, "example.com. Search or
enter address", so there the first word is taken. Without an address, the result
says whether a page is open: the bar's other text (searched words), nothing (a
new tab), or hidden. A dialog is a window of its own and the only one
read while it is open, so what was read last stands until it closes. A browser known to show its address is never called hidden,
because its toolbar has only scrolled away; `GuardStore` remembers that per
installed version of the browser.

## `AdminReceiver.kt`

A `DeviceAdminReceiver` overriding one callback. `onDisableRequested` runs
when Settings is about to deactivate this admin. It reads the configured
action; if it is not `NONE` and the service is running, it calls `act`. Then
it returns the warning (or null). The return must be quick: Settings waits
at most two seconds before proceeding as if null was returned.

The pairing matters: a non-null warning makes Settings wait for an OK, and
the Home press means that OK is never tapped. Either alone is beatable.

## `TamperGuardPlugin.kt`

The Flutter plugin class, implementing `FlutterPlugin` (engine lifecycle),
`ActivityAware` (needs an Activity for the admin prompt),
`MethodCallHandler`, and `ActivityResultListener`.

**Channels.** One method channel, `tamper_guard`, and four event channels:
`tamper_guard/windows`, `tamper_guard/texts`, `tamper_guard/addresses`,
`tamper_guard/enabled`. The first three are fed by `Sinks`; the last watches the two secure settings
keys with a `ContentObserver` and emits the current value on listen.

**Detaching.** `setStreamHandler(null)` does not cancel a live stream, so
`onDetachedFromEngine` calls each handler's `onCancel` by hand; otherwise a
dead engine would keep receiving events and the observer would leak. It also
settles any pending admin prompt so the Dart future does not hang.

**Methods.** `isServiceEnabled`, `openAccessibilitySettings`, `setRules`,
`setTextWatches` (also resets the service's text memory),
`setAddressWatches` (also updates the packages the service hears),
`performGlobalAction`, `isDeviceAdminActive`, `requestDeviceAdmin`,
`removeDeviceAdmin`, `setDeviceAdminDisableWarning`,
`setDeviceAdminDisableAction`.

**`requestAdmin`.** Returns true at once if already active. Needs an
Activity (`NO_ACTIVITY` otherwise) and refuses a second concurrent prompt
(`IN_PROGRESS`). Launches `ACTION_ADD_DEVICE_ADMIN` with the receiver's
component and the explanation, and answers from `onActivityResult` by
re-querying the actual state rather than trusting the result code.

**`removeAdmin`.** `removeActiveAdmin` is asynchronous, so the answer polls
`isAdminActive` every 100 ms up to twenty times and reports whether the
admin is gone.

**Activity lifecycle.** A configuration change (rotation) keeps the pending
prompt; a real detach settles it.

## `Sinks.kt`

Three `CopyOnWriteArraySet`s of `EventSink`, one per stream, plus an `emit`
extension. A copy-on-write set is safe to iterate while another thread adds
or removes a listener, and there are only ever a handful of listeners.

## Build

`android/build.gradle` never applies the Kotlin plugin itself: under AGP 9
the Android plugin compiles Kotlin, and under older toolchains Flutter's
tooling applies the Kotlin plugin for any plugin whose build file does not
mention it. The top-level `kotlin { compilerOptions { jvmTarget } }` block
works with both. Source sets add `src/main/kotlin` and `src/test/kotlin`.
The unit tests need the real `org.json` library, because the Android SDK
jar on the host contains only stubs.

## Logging

Tag `TamperGuard`: `service connected` (info), `setRules N` (info), `act
ACTION shield=MS` (info), and `window pkg=... class=... rules=N` (debug).
`adb logcat -s TamperGuard` shows them.
