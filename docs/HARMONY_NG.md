# Harmony-NG hubs in the Melodious apps

[Harmony-NG](https://github.com/iranl/harmony-ng) is a separate open firmware for the Harmony Hub.
It replaces Logitech's firmware (Melodious runs beside it) and serves its own REST API and
WebSocket on port 8089 (`hub_daemon`, harmony-ng `docs/API.md`). The Android, iPhone/iPad and
desktop apps can control a hub that runs Harmony-NG. This page says what works on each app,
how the apps map Harmony-NG's configuration onto their own, and what is left out.

## Connecting

The apps find a Harmony-NG hub on their own:

| | Android | iOS | Desktop |
| --- | --- | --- | --- |
| mDNS (`_harmony-ng._tcp`, on by default on the hub) | yes | no | yes |
| SSDP (only with the hub's Logitech protocol shim on) | yes | no | yes |
| Subnet sweep | port 8089 too | port 8089 too | no |
| Typed address | any port | any port | any port |

A typed address can use port 8080, 8089 or none: when the host doesn't answer as a Melodious
hub, the app asks `GET /health` on port 8089, and a `"service": "hub_daemon"` answer makes it a
Harmony-NG hub. The saved hub remembers that (`kind: harmony-ng`), so the next connection goes
straight to it. Hubs saved before this change are Melodious hubs.

**Sign-in.** With authentication on (harmony-ng `docs/API.md` section 11), enter the hub's user
name and password in the app. The apps send them as HTTP Basic, which Harmony-NG accepts on
every route and on the WebSocket upgrade. The desktop app shows the hub's own console, which
has its own sign-in page.

## What each app does with a Harmony-NG hub

### Android

The app runs unchanged on top of a translation layer
(`Android/core-protocol/.../harmonyng/`):

- **Remote and activities:** activity list, start and power off, the remote keys, holds
  (WebSocket `send_command` press, hold every 200 ms, release), device pages, live state from
  the WebSocket (`snapshot`, `activity_state`), reload when another client changes the
  configuration (`config_changed`), the sleep timer and Help.
- **Editing activities:** name, devices, inputs, start and end steps, remote keys and on-screen
  buttons, create and delete.
- **Device settings:** delays, repeats (`pressMinRepeats`), power commands, power-on delay,
  "always on" and the IR output.
- **Commands:** learn from the hub's receiver, test, save; paste `name|raw|<code>` or
  `name|keycode|<code>` lines; import from a Logitech catalog package (Harmony-NG encodes
  Logitech's protocols itself).
- **Quick Settings tile, widget and notification remote** work too.

Not available on a Harmony-NG hub from the app (the hub's web console on port 8089 does these):
Bluetooth keyboard setup and scripts, Home Control devices, favorite channels, device screens
for the Touch, a device page's own key edits, correcting a device's tracked state, backups and
restores (Melodious and Harmony-NG use different formats), hub software updates, IRDB CSV
import and the hub light test. Each shows a message that says so.

### iPhone and iPad

The iOS app controls the hub: activities, power off, the remote keys with holds, device pages
and live state. The iOS app has no editing screens on any hub, so it has none here either.

### Desktop

The desktop app's window shows the Melodious web app, which speaks Melodious' API. For a
Harmony-NG hub it shows the hub's own web console (`http://<hub>:8089/`) in the same window
instead, which covers control and editing. The app's menu still opens Settings and the hub
list, and switching to a Melodious hub brings the Melodious web app back. Hub update and
reinstall in the menu explain that Harmony-NG updates itself from its console.

The window may only show the console of the hub that is active, at its exact address; every
other page stays blocked as before, and the console gets no access to the app's own functions.

## How the configuration maps (Android)

The Android app works on Logitech's configuration shape (`ActivityList`, `DeviceList`,
`MapList`). `HarmonyNgConfigAdapter` builds that shape from Harmony-NG's `GET /api/inventory`,
`GET /api/activities` and slot 1's key map (`GET /api/rf-mapping?slot=1`), and turns the
editor's result back into Harmony-NG writes.

| Melodious | Harmony-NG |
| --- | --- |
| Device, commands | `devices.json` device and its `commands` |
| Device inputs | commands named `Input…` (`InputHdmi1` is input `Hdmi1`) |
| Power settings | `powerOnSequence` / `powerOffSequence` (one command each), `powerOnDelay`, `isPowerAlwaysOn`; with no sequences, the `PowerOn`/`PowerOff`/`PowerToggle` commands the hub falls back to |
| "No power control" | empty sequences and `isPowerAlwaysOn: true` |
| Activity roles (picture, volume, controls) | guessed from each device's type and name; Harmony-NG stores only the device list |
| A role's input | the device's first `Input…` step in `startSequence`, written back after its power step |
| Start and end steps | the rest of `startSequence` and `stopSequence`; a step with a delay becomes the step plus a delay |
| Remote keys | key map slot 1, `activities.<id>` (then `-1` and `default`, as the hub looks them up); `PrevChannel` is the hub's `Back` |
| On-screen buttons | key map slot 1, `activities.<id>.screen_buttons` |

What the editor doesn't show is kept as the hub has it:

- A start or end sequence with a `Switched` or `BTCommand` step is shown as "not editable here"
  and saved unchanged.
- Key bindings other than device commands (activity starts, the sleep timer, layers, Off) and
  on-screen buttons that aren't device commands are kept.
- Other key map slots (a second remote, the Bluetooth remote) aren't changed.

Limits:

- Roles aren't stored on the hub, so they are guessed again on every load. The keys and the
  sequences they produced are stored.
- An activity without key bindings on the hub gets the editor's default keys in the app until
  it is saved; the physical remote uses what the hub has.
- A new activity's id comes from the hub (the lowest free number), read back after the save.
- Ids that aren't numbers (possible in a hand-edited file) get a stable stand-in number in the
  app and are mapped back on every write and send. Live updates report such an activity by its
  own id until the next poll.

## Testing

The apps' Harmony-NG code is tested against the real `hub_daemon`, built for the host with
mock hardware by harmony-ng's own test harness:

```sh
# in a harmony-ng checkout
python3 -c "import sys; sys.path.insert(0, 'tests'); import hub_harness, time; \
  h = hub_harness.HubHarness(port=8089); h.start(); print('up'); time.sleep(3600)"

# then, in this repository
cd Android && HARMONY_NG_TEST_HOST=127.0.0.1:8089 ./gradlew :core-protocol:test --tests 'app.melodious.protocol.harmonyng.*'
cd desktop && HARMONY_NG_TEST_HOST=127.0.0.1:8089 node --test test/harmony-ng.test.mjs
```

The iOS tests (`ios/Melodious/MelodiousTests/HarmonyNgTests.swift`) take the same variable.
Without it, only the live tests are skipped. The live tests change the hub's configuration, so
start a fresh harness for each run.
