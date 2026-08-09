{
  description = "A flake to build nix-on-droid apk";

  inputs = {
    # nixos-26.05, deliberately not unstable: the aarch64-linux packages exist
    # to be built ON a nix-on-droid device, whose android-glibc tracks the
    # 26.05 glibc line.  Toolchain binaries from the same nixpkgs line are the
    # proven-working combination there; a mismatched line surfaces as
    # "version `GLIBC_x.yy' not found" at build time.
    nixpkgs.url = "github:nixos/nixpkgs/nixos-26.05";

    # gradle2nix only for buildGradlePackage
    # lockFile generation in nix/deps-scripts.nix
    gradle2nix.url = "github:tadfisher/gradle2nix/v2";
    # Same nixpkgs, same reason: the offline-repo fetchers and the builder's
    # stdenv must also run on-device.
    gradle2nix.inputs.nixpkgs.follows = "nixpkgs";
    # android-nixpkgs.url = "github:tadfisher/android-nixpkgs/stable";
    # android-nixpkgs.inputs.nixpkgs.follows = "nixpkgs";
    # can't get it to work with ndk, hit https://github.com/tadfisher/android-nixpkgs/issues/113
  };

  outputs =
    {
      self,
      nixpkgs,
      gradle2nix,
      ...
    }:
    let
      inherit (nixpkgs) lib;

      # x86_64-linux builds with Google's prebuilt SDK/NDK via androidenv, as
      # upstream always has.  aarch64-linux exists so the app can be compiled
      # natively on the device it targets (nix-on-droid): Google publishes no
      # aarch64-Linux host tools, so that arm swaps androidenv for repacked
      # aarch64-host build-tools + NDK — see nix/ondevice-toolchain.nix.
      systems = [
        "x86_64-linux"
        "aarch64-linux"
      ];
      forAllSystems = f: lib.genAttrs systems (system: f (mkFor system));

      buildToolsVersion = "30.0.3";
      aapt2buildToolsVersion = "33.0.2"; # fixes ERROR:AAPT: unknown option '--source-path'.

      mkFor =
        system:
        let
          isOndevice = system == "aarch64-linux";
          pkgs = import nixpkgs {
            inherit system;
            config.android_sdk.accept_license = true;
            config.allowUnfree = true;
            # Gradle 7 is EOL and flagged in nixpkgs, but AGP 7.4.2 (this
            # project's build) supports nothing newer than the 7.x line.
            config.permittedInsecurePackages = [ "gradle-7.6.6" ];
          };
          android = pkgs.androidenv.composeAndroidPackages {
            includeNDK = true;
            ndkVersions = [
              "22.1.7171670"
              "23.1.7779620"
              # "21.1.6352462" # jitpack_ndk_version ?
            ];
            platformVersions = [
              "28"
              "30"
            ];
            buildToolsVersions = [
              buildToolsVersion
              aapt2buildToolsVersion
            ];
            includeEmulator = false;
            includeSystemImages = false;
          };
          # 17, not 11: Gradle 7.6 and AGP 7.4 both support it, and it is the
          # JDK line proven to run on-device.
          jdk = pkgs.jdk17_headless;
          # Gradle 7.6.x (gradleGen is gone from nixpkgs); AGP 7.4.2 needs >= 7.5.
          gradle = pkgs.gradle-packages.gradle_7;

          ondeviceTools = pkgs.callPackage ./nix/ondevice-toolchain.nix { };

          # On-device the SDK directory is composed inside $NIX_BUILD_TOP at
          # build time, not in the store.  Two facts force this shape:
          #   (1) The NDK host tools (and aapt2) are bionic binaries without
          #       the nix-on-droid libc path translation — static ones see the
          #       raw filesystem, so every path they receive must resolve for
          #       the KERNEL.  /nix/store does not; its real mount does.
          #   (2) nix-on-droid sets nix's build-dir under the installation
          #       prefix, so $NIX_BUILD_TOP is a real path, and symlinks whose
          #       targets carry the real store prefix stay resolvable however
          #       they are reached (ndk-build derives all its make/clang paths
          #       from logical pwd, which keeps the $NIX_BUILD_TOP prefix).
          # The real prefix is recovered from $NIX_BUILD_TOP itself, with the
          # applicationId-derived prefix as fallback.
          ondevicePreBuild = ''
            case "$NIX_BUILD_TOP" in
              */nix/var/nix/builds/*)
                realRoot="''${NIX_BUILD_TOP%%/nix/var/nix/builds/*}" ;;
              *)
                realRoot=/data/data/com.termux.nix/files/usr ;;
            esac
            echo "ondevice: real store prefix: $realRoot"

            sdk="$NIX_BUILD_TOP/android-sdk"
            mkdir -p "$sdk/licenses" "$sdk/platforms" "$sdk/build-tools" "$sdk/ndk" "$NIX_BUILD_TOP/tmp"
            printf '\n8933bad161af4178b1185d1a37fbf41ea5269c55\nd56f5187479451eabf01fb78af6dfcb131a6481e\n24333f8a63b6825ea9c5514f83c2829b004d1fee\n' \
              > "$sdk/licenses/android-sdk-license"
            ln -s "$realRoot${ondeviceTools.platform30}" "$sdk/platforms/android-30"
            ln -s "$realRoot${ondeviceTools.buildTools}/build-tools/30.0.3" "$sdk/build-tools/30.0.3"
            ln -s "$realRoot${ondeviceTools.ndk}/libexec/android-ndk" "$sdk/ndk/${ondeviceTools.ndk.ndkVersion}"

            echo "sdk.dir=$sdk" > local.properties

            # aapt2 is exec'd by the Gradle JVM but then opens files itself,
            # so it too gets the kernel-resolvable path.
            export GRADLE_OPTS="''${GRADLE_OPTS:-} -Dorg.gradle.project.android.aapt2FromMavenOverride=$sdk/build-tools/30.0.3/aapt2"
            # Only the NDK's static tools read TMPDIR; it must be real.
            export TMPDIR="$NIX_BUILD_TOP/tmp"
          '';

          # https://github.com/Cliquets/scrcpy/blob/main/flake.nix
          extraGradleFlags = [
            "--offline"
            "--no-daemon"
          ]
          # override aapt2 (on-device this is done in ondevicePreBuild, where
          # the composed SDK's path is known)
          ++ lib.optional (!isOndevice)
            "-Dorg.gradle.project.android.aapt2FromMavenOverride=${android.androidsdk}/libexec/android-sdk/build-tools/${aapt2buildToolsVersion}/aapt2";
          overrideGradleFlags =
            drv:
            drv.overrideAttrs (prev: {
              gradleFlags = (prev.gradleFlags or [ ]) ++ extraGradleFlags;
            });
          buildGradlePackage =
            args: overrideGradleFlags (gradle2nix.builders.${system}.buildGradlePackage args);

          # TODO use newScope or overlays like status-im app does
          scripts = pkgs.callPackage ./nix/deps-scripts.nix {
            inherit gradle;
            go-maven-resolver = pkgs.callPackage ./nix/go-maven-resolver.nix { };
          };
        in
        {
          inherit
            system
            isOndevice
            pkgs
            android
            jdk
            gradle
            ondeviceTools
            ondevicePreBuild
            buildGradlePackage
            scripts
            ;
        };
    in
    {
      packages = forAllSystems (
        s:
        {
          default = s.buildGradlePackage (
            {
              pname = "nix-on-droid-app";
              version = "0.118.3";
              src = lib.cleanSource ./.;
              lockFile = ./nix/gradle.lock;

              inherit (s) gradle;
              buildJdk = s.jdk;

              gradleBuildFlags = [ "assembleRelease" ];

              installPhase = ''
                mkdir $out
                cp -r app/build/outputs/* $out
              '';
            }
            // (
              if s.isOndevice then
                {
                  preBuild = s.ondevicePreBuild;
                  # Upstream's own env hook for android.ndkVersion (see
                  # app/build.gradle); the repacked NDK's Pkg.Revision.
                  JITPACK_NDK_VERSION = s.ondeviceTools.ndk.ndkVersion;
                }
              else
                {
                  ANDROID_SDK_ROOT = "${s.android.androidsdk}/libexec/android-sdk";
                  ANDROID_NDK_ROOT = "${s.android.androidsdk}/ndk-bundle";
                  nativeBuildInputs = [ s.android.androidsdk ];
                }
            )
          );
        }
        // lib.optionalAttrs (!s.isOndevice) {
          # Lockfile-regeneration helper; Go does not build on-device without
          # a proot shim, and the lock only needs regenerating where the full
          # androidenv toolchain lives anyway.
          go-maven-resolver = s.pkgs.callPackage ./nix/go-maven-resolver.nix { };
        }
        // lib.optionalAttrs s.isOndevice {
          # Sign an APK produced by `nix build .#default` (assembleRelease is
          # unsigned unless the KEYSTORE_* env vars are set — see
          # app/build.gradle).  Usage:
          #   KEYSTORE_FILE=... KEYSTORE_PASSWORD=... KEYSTORE_KEY_ALIAS=... \
          #   KEYSTORE_KEY_PASSWORD=... nix run .#sign-release -- in.apk out.apk
          sign-release = s.pkgs.writeShellApplication {
            name = "sign-release";
            runtimeInputs = [ s.jdk ];
            text = ''
              in_apk=''${1:?usage: sign-release <in.apk> [out.apk]}
              out_apk=''${2:-''${in_apk%.apk}-signed.apk}
              : "''${KEYSTORE_FILE:?set KEYSTORE_FILE to the keystore path}"
              : "''${KEYSTORE_PASSWORD:?set KEYSTORE_PASSWORD}"
              : "''${KEYSTORE_KEY_ALIAS:?set KEYSTORE_KEY_ALIAS}"
              : "''${KEYSTORE_KEY_PASSWORD:?set KEYSTORE_KEY_PASSWORD}"

              # zipalign is a bionic binary: give it the kernel-resolvable
              # store path (see nix/ondevice-toolchain.nix).
              realRoot=''${NIX_ON_DROID_REAL_ROOT:-/data/data/com.termux.nix/files/usr}
              bt="$realRoot${s.ondeviceTools.buildTools}/build-tools/30.0.3"

              tmp=$(mktemp -d)
              trap 'rm -rf "$tmp"' EXIT
              "$bt/zipalign" -f -p 4 "$in_apk" "$tmp/aligned.apk"
              java -cp "$bt/lib/apksigner.jar" com.android.apksigner.ApkSignerTool sign \
                --ks "$KEYSTORE_FILE" \
                --ks-pass env:KEYSTORE_PASSWORD \
                --ks-key-alias "$KEYSTORE_KEY_ALIAS" \
                --key-pass env:KEYSTORE_KEY_PASSWORD \
                --out "$out_apk" \
                "$tmp/aligned.apk"
              java -cp "$bt/lib/apksigner.jar" com.android.apksigner.ApkSignerTool verify "$out_apk"
              echo "signed: $out_apk"
            '';
          };
        }
      );

      devShells = forAllSystems (s: {
        default =
          if s.isOndevice then
            # On-device shell: composes the same SDK layout as the nix build,
            # but under ~/.cache so `gradle assembleDebug` works interactively.
            s.pkgs.mkShellNoCC {
              JAVA_HOME = s.jdk.home;
              JITPACK_NDK_VERSION = s.ondeviceTools.ndk.ndkVersion;
              packages = [
                s.jdk
                s.gradle
              ];
              shellHook = ''
                realRoot=''${NIX_ON_DROID_REAL_ROOT:-/data/data/com.termux.nix/files/usr}
                sdk="$HOME/.cache/nix-on-droid-app/android-sdk"
                rm -rf "$sdk"
                mkdir -p "$sdk/licenses" "$sdk/platforms" "$sdk/build-tools" "$sdk/ndk"
                printf '\n8933bad161af4178b1185d1a37fbf41ea5269c55\nd56f5187479451eabf01fb78af6dfcb131a6481e\n24333f8a63b6825ea9c5514f83c2829b004d1fee\n' \
                  > "$sdk/licenses/android-sdk-license"
                ln -s "$realRoot${s.ondeviceTools.platform30}" "$sdk/platforms/android-30"
                ln -s "$realRoot${s.ondeviceTools.buildTools}/build-tools/30.0.3" "$sdk/build-tools/30.0.3"
                ln -s "$realRoot${s.ondeviceTools.ndk}/libexec/android-ndk" "$sdk/ndk/${s.ondeviceTools.ndk.ndkVersion}"
                if [ -f settings.gradle ]; then
                  echo "sdk.dir=$sdk" > local.properties
                fi
                export GRADLE_OPTS="''${GRADLE_OPTS:-} -Dorg.gradle.project.android.aapt2FromMavenOverride=$sdk/build-tools/30.0.3/aapt2"
                echo "on-device Android SDK composed at $sdk"
              '';
            }
          else
            s.pkgs.mkShellNoCC {
              JAVA_HOME = s.jdk.home;
              ANDROID_SDK_ROOT = "${s.android.androidsdk}/libexec/android-sdk";
              ANDROID_NDK_ROOT = "${s.android.androidsdk}/ndk-bundle";
              packages = [
                s.jdk
                s.gradle
                s.android.androidsdk
                s.android.platform-tools

                s.scripts.resolve-gradle-deps
                s.scripts.regen-lock
                s.scripts.build-apk

                s.scripts.url2json
                s.scripts.gen-deps-lock
                self.packages.${s.system}.go-maven-resolver
              ];
            };
      });
    };
}
