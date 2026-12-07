# Staying connected

The phone and the glasses talk over one Bluetooth Classic link. The glasses listen; the phone
connects. This page covers how each side keeps that link alive, and what the wearer is told when
it cannot.

## Phone

- `PhoneLinkService` is a foreground service. Android restarts it if the app process dies, and it
  reconnects to the chosen glasses.
- `LinkRestartReceiver` starts it again after the phone restarts or the app updates.
- Retries never stop while glasses are chosen. The wait between them grows to at most 8 s.
- It retries at once when Bluetooth turns on, when the glasses' radio links to the phone, and when
  the app comes to the foreground.
- After failed attempts the phone says why, with one action (`LinkTrouble`):

| Cause | How the phone tells | Shown |
|---|---|---|
| Bluetooth off on the phone | The adapter is off | "Bluetooth is off" · Turn on |
| HUD app not running on the glasses | Two attempts in a row refused within 2.5 s: the glasses answered, but nothing listened | "Open the app on your glasses" · Try again |
| Glasses off or out of range | Three failed attempts. Each takes several seconds: the radio's page timeout | "Can’t reach your glasses" · Try again |
| Glasses set up for another phone | Two links the glasses accepted and then closed before reporting | "Glasses are set up for another phone" · Try again |

## Glasses

- `CompanionService` is a sticky foreground service. After a crash or a low-memory kill, Android
  restarts it within seconds, and it listens again.
- With Bluetooth off it keeps running and listens again when Bluetooth returns.
- When the phone link drops, the glasses say "Phone disconnected. Reconnecting." After 20 s
  without the phone, the card asks the wearer to open MoCHI Glasses on the phone.

### Rokid system rules

Two rules in the Rokid system shape this design. Neither can be configured.

- **Third-party apps that hold a task are force-stopped.** This happens when the temples fold, when
  another system scene opens, and when the phone app exits the current app. The system assistant
  lists the top running tasks and force-stops every non-system package among them. The package
  whitelist is fixed.
  - A force-stop also ends the service, and nothing can restart a force-stopped app except opening it.
  - Android also turns off a force-stopped app's accessibility services. Rokid glasses offer no switch
    for drawing over other apps, so there the HUD draws its cards through its accessibility service, **MoCHI Glasses HUD cards**.
    After a force-stop, the setup screen asks for that switch again before companion mode starts.
  - So the HUD keeps no task while the glasses are off the face. On the system's take-off and fold
    broadcasts (`com.rokid.sprite.ACTION_TAKE_STATUS_CHANGED`, `ACTION_LEG_STATUS_CHANGED`), it
    closes every task of its own and keeps the Guide input window closed until the glasses are back on.
  - The setup screen ends its own task once companion mode runs.
- **Manifest receivers never start a third-party app whose process is not running.** Boot, update
  and Bluetooth broadcasts are dropped, battery whitelist or not. So the glasses cannot restart
  themselves after a reboot, an update or a force-stop.
  - Recovery is one step for the wearer: open MoCHI Glasses HUD on the glasses. Its setup screen
    starts companion mode, and the phone, still retrying, connects within seconds.

## Checking it

Debuggable builds can simulate taking the glasses off:

```sh
adb -s <glasses> shell am broadcast -a org.mochiapps.glasses.DEMO -p org.mochiapps.glasses.wearable --es cmd wear --es file off
adb -s <glasses> shell dumpsys activity recents | grep mochiapps   # no task left
```

Measured on a OnePlus phone and Rokid glasses:

| Event | Back without help |
|---|---|
| Glasses app process killed | 5 s |
| Phone app process killed | 4 s |
| Bluetooth off and on, on the glasses | 7 s after it is on |
| Bluetooth off and on, on the phone | 3 s after it is on |
| Phone app force-stopped, then opened | 2 s after opening |
| Glasses app force-stopped or updated, then opened on the glasses | under 8 s after opening |
