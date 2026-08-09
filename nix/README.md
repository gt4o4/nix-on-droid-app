# Building with Nix

The flake builds the APK on two systems:

| system | toolchain | where it runs |
|---|---|---|
| `x86_64-linux` | nixpkgs `androidenv` (Google's prebuilt SDK/NDK) | any x86_64 Linux |
| `aarch64-linux` | repacked aarch64-host build-tools + NDK (`ondevice-toolchain.nix`) | **on a nix-on-droid device itself** |

```sh
nix build .#default        # unsigned release APK under result/apk/release/
nix develop                # shell with gradle + jdk (+ composed SDK on-device)
```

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
tool:

```sh
nix run .#sign-release -- result/apk/release/termux-app_*.apk signed.apk
```

Generate a keystore once with
`keytool -genkeypair -keystore <file> -storetype PKCS12 -alias nix-on-droid
-keyalg RSA -keysize 4096 -validity 10950`.

> **Warning — installing over an existing app:** Android only installs an
> upgrade when the signer matches the installed APK. The F-Droid build is
> signed by F-Droid's key, so a locally-signed APK cannot replace it, and
> uninstalling nix-on-droid deletes its entire rootfs under
> `/data/data/com.termux.nix`. Use a self-signed lineage only on fresh
> installs (or migrate deliberately, with your data backed up).

## Regenerating the dependency lock

`nix/gradle.lock` pins every Maven artifact (URL + SRI hash) and is
architecture-independent — regenerate it from the `x86_64-linux` dev shell
with the `regen-lock` script when Gradle dependencies change.
