# Building with Nix

The flake builds the APK on two systems:

| system | toolchain | where it runs |
|---|---|---|
| `x86_64-linux` | nixpkgs `androidenv` (Google's prebuilt SDK/NDK) | any x86_64 Linux |
| `aarch64-linux` | repacked aarch64-host build-tools + NDK (`ondevice-toolchain.nix`) | **on a nix-on-droid device itself** |

```sh
nix build .#default        # unsigned release under result/apk/release/: the app and its split
nix build .#app            # the app alone (Gradle)
nix build .#services       # the split alone (seconds)
nix develop                # shell with gradle + jdk (+ composed SDK on-device)
```

## The split

`services.apk` is a split of the app (`services/`): the parts that the terminal's programs and the
system reach in it, kept out of the terminal itself.

- `ProviderDoor` opens a content provider for a program of the terminal (`dhz` reaches Dhizuku
  through it as this app);
- `TermuxAccessibilityService` does nothing and asks for no events: switched on, Android keeps the
  app bound;
- `TermuxDeviceAdminReceiver` lets the app be made a device administrator or an owner.

It is built by `services/build.sh` with aapt2, javac and d8, not by Gradle: its dynamic-feature
plugin would copy the components into the app's manifest as well. Android takes components and
application meta-data from a split and nothing else, so every `<uses-permission>` stays in
`app/src/main/AndroidManifest.xml`.

A split carries the app's version code and signature. Install both in one session, or the split
later on top of the running app:

```sh
pm install-create                              # as the shell user (adb, rish): prints the session
pm install-write SESSION base.apk app-signed.apk
pm install-write SESSION services.apk services-signed.apk
pm install-commit SESSION

pm install -p a.x --dont-kill services-signed.apk
```

A plain `pm install app.apk` replaces the package and drops the split; an administrator or owner
whose receiver is gone with it is removed by Android.

Google publishes no aarch64-Linux host SDK or NDK, so the aarch64 arm uses
[lzhiyong/termux-ndk](https://github.com/lzhiyong/termux-ndk) rebuilds that run
natively on Android, plus the (architecture-independent) `platforms;android-30`
archive from dl.google.com. See the header of `ondevice-toolchain.nix` for why
the SDK directory is composed inside the build directory at build time.

## Release signing

`assembleRelease` is unsigned by default (that keeps CI and F-Droid builds
reproducible). Set the four `KEYSTORE_*` variables to sign in-build — this
works in `nix develop` and plain `./gradlew` runs:

```sh
export KEYSTORE_FILE=$HOME/.keystores/nix-on-droid-release.jks
export KEYSTORE_PASSWORD=...
export KEYSTORE_KEY_ALIAS=nix-on-droid
export KEYSTORE_KEY_PASSWORD=...
gradle assembleRelease     # signed APK
```

A pure `nix build` deliberately cannot read your keystore (secrets must not
enter the store); sign its output afterwards — on-device the flake ships the
tool. Both APKs get the same key:

```sh
nix run .#sign-release -- result/apk/release/termux-app_*.apk app-signed.apk
nix run .#sign-release -- result/apk/release/services.apk services-signed.apk
```

Generate a keystore once with
`keytool -genkeypair -keystore <file> -storetype PKCS12 -alias nix-on-droid
-keyalg RSA -keysize 4096 -validity 10950`.

> **Warning — installing over an existing app:** Android only installs an
> upgrade when the signer matches the installed APK. The F-Droid build is
> signed by F-Droid's key, so a locally-signed APK cannot replace it, and
> uninstalling nix-on-droid deletes its entire rootfs under
> `/data/data/a.x`. Use a self-signed lineage only on fresh
> installs (or migrate deliberately, with your data backed up).

## Regenerating the dependency lock

`nix/gradle.lock` pins every Maven artifact (URL + SRI hash) and is
architecture-independent — regenerate it from the `x86_64-linux` dev shell
with the `regen-lock` script when Gradle dependencies change.
