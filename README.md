# Quest Rewind

Browse every version of your Quest apps, download the ones you own, and switch between them without losing your backup.

It does the jobs of [OculusDB](https://codeberg.org/Kaiya/OculusDB) (finding old versions) and [QuestAppVersionSwitcher](https://codeberg.org/kaiya/QuestAppVersionSwitcher) (installing them) in one program, for any app rather than mainly Beat Saber. It is a new program and contains no code from either.

## What it does

- **Finds versions.** Combines Meta's own lists with OculusDB, and keeps its own database so versions stay listed after a source drops them. It works when OculusDB is down.
- **Downloads with your own login.** Uses the `oc_ac_at` login token that Meta's website uses today. QuestAppVersionSwitcher's manual login (as of its last GitHub version, May 2026) refuses anything that does not start with `FRL`.
- **Reliable downloads.** Parallel, with pause and resume that survive dropped connections and restarts. Game data (OBB) comes along, and DLC you own if you want it. The result is checked before it enters your library.
- **Safe switching.** Checks the stored files, backs up what is installed, and only then removes it. If the install fails, your previous version is put back.
- **Pins.** Tells you when the headset has updated an app away from the version you chose, with one button to go back.
- **Watches.** Lists new versions of apps you follow, and can download each one so you always have it.
- **Library.** Keeps downloads, backups and imported APKs, with notes, export and import.
- **Check-up page.** Shows whether your login, Meta, OculusDB and the headset are working, instead of leaving you to guess.

## Two ways to run it

| | On a computer | On the headset |
|---|---|---|
| Needs | Java 17 or newer, developer mode | Developer mode, once, to install it |
| Connects by | USB or Wi-Fi (ADB) | Nothing, it runs there |
| Backs up app and game data (OBB) | Yes | Yes |
| Backs up `Android/data` files (custom songs, some settings) | Yes | No, Android blocks it |
| Asks before each install and uninstall | In the page | In the page, and again by the system |

**Computer:** run this, and your browser opens.

```bash
java -jar quest-rewind.jar
```

**Headset:** install the APK with SideQuest or `adb install`, then find it under Unknown Sources.

## Logging in

You can browse without logging in. Downloads need your own Meta login, and Meta only serves apps your account owns.

On the headset, press **Log in** and use Meta's page. On a computer:

1. Log in at [secure.oculus.com](https://secure.oculus.com/).
2. Press F12, open **Application** (**Storage** in Firefox), then **Cookies**.
3. Copy the value of `oc_ac_at` and paste it into Quest Rewind.

The token works like a password. It is stored unencrypted in your user folder (`~/.quest-rewind/settings.json`, readable only by you on Mac and Linux), and sent only to Meta. Never share it.

## Know the limits

- **Progress stored inside an app cannot be backed up** without root. Going back a version means Android deletes it, unless the game has cloud saves. The app says so before it does anything.
- **Meta decides what can be downloaded.** Versions marked *Unlisted* are in no release channel any more, and Meta often refuses them.
- **The headset may update an app again.** Turn off automatic app updates in its settings. Pins tell you when it happened.
- **PC (Rift) apps** are listed, but cannot be downloaded or switched.
- **On the headset, uninstalling Quest Rewind deletes its library.**
- Meta's service is undocumented and changes. If version lists break, a query id can be replaced without a new release: add it to `settings.json`, for example `"docIds": {"versions": "123"}`. The names are in [`MetaApi.java`](core/src/main/java/dev/questrewind/core/MetaApi.java).

## Building

```bash
gradle test :desktop:jar
```

The result is `desktop/build/libs/quest-rewind.jar`. With the Android SDK installed and `ANDROID_HOME` set, this builds the headset app:

```bash
gradle :android:assembleDebug
```

| Folder | Contents |
|---|---|
| `core` | Everything shared: version database, downloads, library, switching, web page |
| `desktop` | Reaches the headset through ADB |
| `android` | Runs on the headset |

Not affiliated with Meta. Released under the [MIT license](LICENSE).
