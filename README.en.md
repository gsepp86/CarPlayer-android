# CarPlayer

🇮🇹 [Versione italiana](README.md)

Offline music player for Android head units (and phones) with a simple interface and big buttons for use in the car.

🌐 **Language:** the program interface is available in **Italian and English** — choose it in Settings (gear icon) > Language. Italian is the default.

![Screenshot](preview/anteprima-orizzontale.png)

## Features

- Spinning vinyl (or cassette, equalizer, wave, coloured smoke) with album cover
- Optional **record scratch (DJ)**, off by default (Settings → **Record scratch (DJ)** → Save): vinyl view only — drag the record in a circle, one turn is about 3 seconds of track; forwards speed and pitch follow your hand, backwards is a scrub with frequent seeks (not true reverse audio). Volume drops while you hold the record and returns on release; a short tap is still play/pause. Cassette and other animations are unchanged.
- Folder queue, favourites, search across all music folders
- Background playback, steering-wheel/Bluetooth controls, ducking for other audio
- Full-screen call screen and Bluetooth phone options synced with CarLauncherCP
- In-app update from GitHub releases

## Download

Download the latest version from the [Releases](https://github.com/gsepp86/CarPlayer-android/releases) page of this repository, if available. For build instructions, see the [Italian README](README.md).

## Support the project

If you would like to support my work, press the button below to donate an amount of your choice. Thank you if you do! 😉

<a href="https://paypal.me/PeppeCP"><img src="https://img.shields.io/badge/Donate-PayPal-blue.svg?logo=paypal&style=for-the-badge" alt="Donate via PayPal" width="220"></a>

## License

MIT © Peppe CP. Created by Peppe CP with the help of AI.

## Building locally (signing)

The signing key is not in the repository. To build the release on your own PC, keep your private copy of the `.jks` file outside the project and create a `keystore.properties` file in the project root (never publish it; already in `.gitignore`):

```properties
storeFile=/private/path/carplayer.jks
storePassword=your-password
keyAlias=carplayer
keyPassword=your-password
```

Alternatively use the `KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` environment variables (the way GitHub Actions uses repository secrets).
