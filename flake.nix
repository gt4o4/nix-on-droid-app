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

      # AGP 8.13.2's default and minimum revision — and exactly what the
      # aarch64 lzhiyong repack ships, so both arms use the same version and
      # the old aapt2buildToolsVersion split (33.0.2 for '--source-path') is
      # obsolete.
      buildToolsVersion = "35.0.0";

      mkFor =
        system:
        let
          isOndevice = system == "aarch64-linux";
          pkgs = import nixpkgs {
            inherit system;
            config.android_sdk.accept_license = true;
            config.allowUnfree = true;
          };
          android = pkgs.androidenv.composeAndroidPackages {
            includeNDK = true;
            # == upstream gradle.properties ndkVersion (and the aarch64
            # repack's Pkg.Revision).
            ndkVersions = [ "29.0.14206865" ];
            platformVersions = [ "36" ];
            buildToolsVersions = [ buildToolsVersion ];
            includeEmulator = false;
            includeSystemImages = false;
          };
          # On-device, Java and make hand names of files to the NDK's
          # bionic-static tools (clang, python), which know only the kernel's,
          # and the libc of the phone gives them others: Gradle would
          # canonicalize the whole project onto /nix/....  A program with this
          # bit in the e_flags of its ELF header gets the kernel's names
          # (EF_ANDROID_REAL_NAMES in Wenri/glibc).
          withRealNames =
            original: program:
            pkgs.runCommandLocal original.name { nativeBuildInputs = [ pkgs.nix ]; } ''
              nix-store --dump ${original} \
                | sed "s|${baseNameOf original}|$(basename $out)|g" \
                | nix-store --restore $out
              chmod u+w $out/${program}
              printf '\200' | dd of=$out/${program} bs=1 seek=51 conv=notrunc
            '';
          # Gradle 9 requires Java 17+ and AGP 8.13's minimum is JDK 17; this
          # is also the JDK line proven to run on-device.
          jdk =
            if isOndevice then
              let
                java = withRealNames pkgs.jdk17_headless "lib/openjdk/bin/java";
              in
              java // { home = "${java}/lib/openjdk"; }
            else
              pkgs.jdk17_headless;
          # Exactly 9.2.1, matching gradle/wrapper (gradleGen became
          # gradle-packages.mkGradle in nixpkgs; same spec).
          gradle = pkgs.gradle-packages.mkGradle {
            version = "9.2.1";
            hash = "sha256-cvRMn468sa9Dg49F7lxKqcVESJizRoqz9K97YHbFvD8=";
            defaultJava = jdk;
          };

          ondeviceTools = pkgs.callPackage ./nix/ondevice-toolchain.nix { };

          # On-device the SDK directory is composed inside $NIX_BUILD_TOP at
          # build time, not in the store.  Two facts force this shape:
          #   (1) The NDK host tools (and aapt2) are bionic binaries without
          #       the nix-on-droid libc path translation — static ones see the
          #       raw filesystem, so every path they receive must resolve for
          #       the KERNEL.  /nix/store does not; its real mount does.
          #   (2) nix-on-droid sets nix's build-dir to a directory of the app
          #       (its cache; beside the root until 2026-12), so
          #       $NIX_BUILD_TOP is a real path, and symlinks whose
          #       targets carry the real store prefix stay resolvable however
          #       they are reached (ndk-build derives all its make/clang paths
          #       from logical pwd, which keeps the $NIX_BUILD_TOP prefix).
          # The real prefix is recovered from $NIX_BUILD_TOP itself, with the
          # applicationId-derived prefix as fallback.
          #
          # This runs as preConfigure, not preBuild: the same kernel-vs-libc
          # split bites the Gradle JVM itself — its NIO readAttributes stat
          # does not go through the libc translation (statx), so the offline
          # Maven repo must ALSO be addressed by its real path, and the
          # setup hook consumes $gradleInitScript during configurePhase.
          ondevicePreConfigure = ''
            # The daemon may hand out the build dir in its real form
            # (/data/.../usr/nix/var/nix/builds/...) or its translated form
            # (/nix/var/nix/builds/...); recover both the real store prefix
            # and the real build-top.  The root is the app's files directory,
            # and Nix builds in the app's cache; the constant names this app
            # itself, the one nix-on-droid app there is, for a build
            # directory of another shape.
            case "$NIX_BUILD_TOP" in
              /data/*/cache/nix-builds/*)
                realRoot="''${NIX_BUILD_TOP%%/cache/nix-builds/*}/files"
                realTop="$NIX_BUILD_TOP" ;;
              /data/*/nix/var/nix/builds/*)
                realRoot="''${NIX_BUILD_TOP%%/nix/var/nix/builds/*}"
                realTop="$NIX_BUILD_TOP" ;;
              /nix/var/nix/builds/*)
                realRoot=/data/data/a.x/files
                realTop="$realRoot$NIX_BUILD_TOP" ;;
              *)
                realRoot=/data/data/a.x/files
                realTop="$NIX_BUILD_TOP" ;;
            esac
            echo "ondevice: real store prefix: $realRoot; real build top: $realTop"

            # Re-enter the source tree through its kernel-visible path.
            # Every path the Gradle JVM derives from cwd (externalNativeBuild
            # scripts, NDK output dirs) ends up as argv to bionic-static NDK
            # tools, so the whole tree must be addressed kernel-resolvably.
            cd "$realTop/$(basename "$PWD")"

            # Rebind the offline-repo init script to the repo's real path:
            # the Gradle JVM's NIO metadata stat bypasses the libc translation
            # and cannot see file:/nix/store/... ("metaData is null").
            sed "s|file:/nix/store/|file:$realRoot/nix/store/|g" \
              "$gradleInitScript" > "$realTop/init-real.gradle"
            gradleInitScript="$realTop/init-real.gradle"

            sdk="$realTop/android-sdk"
            mkdir -p "$sdk/licenses" "$sdk/platforms" "$sdk/build-tools" "$sdk/ndk" "$realTop/tmp"
            printf '\n8933bad161af4178b1185d1a37fbf41ea5269c55\nd56f5187479451eabf01fb78af6dfcb131a6481e\n24333f8a63b6825ea9c5514f83c2829b004d1fee\n' \
              > "$sdk/licenses/android-sdk-license"
            # Real copies, not symlinks: AGP's build-tools/platform discovery
            # walks the SDK without following directory symlinks ("Failed to
            # find Build Tools revision ...").  The NDK is resolved by an
            # explicit ndkVersion dir check that does follow symlinks, so a
            # link (with a kernel-resolvable target for its static tools)
            # suffices there.
            cp -a "${ondeviceTools.platform36}" "$sdk/platforms/android-36"
            cp -a "${ondeviceTools.buildTools}/build-tools/${buildToolsVersion}" "$sdk/build-tools/${buildToolsVersion}"
            # Writable, unlike the store trees the copies come from: sdklib
            # persists generated package metadata into the package dirs when
            # it parses a legacy (source.properties-only) layout.
            chmod -R u+w "$sdk"
            ln -s "$realRoot${ondeviceTools.ndk}/libexec/android-ndk" "$sdk/ndk/${ondeviceTools.ndk.ndkVersion}"

            echo "sdk.dir=$sdk" > local.properties

            # ndk-build honors a preset GNUMAKE.  Use nixpkgs' make rather
            # than the NDK's bundled one: the bundled make is a bionic-static
            # binary and dies of SIGSYS under the nix build's seccomp filter
            # (glibc binaries get the SIGSYS emulation from android-glibc's
            # ld.so; static bionic ones have no libc to catch it).  The NDK's
            # clang is also bionic-static but demonstrably survives.
            export GNUMAKE=${withRealNames pkgs.gnumake "bin/make"}/bin/make

            # aapt2 is exec'd by the Gradle JVM but then opens files itself,
            # so it too gets the kernel-resolvable path.
            export GRADLE_OPTS="''${GRADLE_OPTS:-} -Dorg.gradle.project.android.aapt2FromMavenOverride=$sdk/build-tools/${buildToolsVersion}/aapt2"
            # Real for the NDK's static tools, and also where the setup hook
            # mktemp's GRADLE_USER_HOME.
            export TMPDIR="$realTop/tmp"
          '';

          # https://github.com/Cliquets/scrcpy/blob/main/flake.nix
          extraGradleFlags = [
            "--offline"
            "--no-daemon"
          ]
          # override aapt2 (on-device this is done in ondevicePreBuild, where
          # the composed SDK's path is known)
          ++
            lib.optional (!isOndevice)
              "-Dorg.gradle.project.android.aapt2FromMavenOverride=${android.androidsdk}/libexec/android-sdk/build-tools/${buildToolsVersion}/aapt2";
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
            ondevicePreConfigure
            buildGradlePackage
            scripts
            ;
        };
    in
    {
      packages = forAllSystems (
        s:
        let
          # The split is installed into the app, so both carry what app/build.gradle and
          # gradle.properties say.
          setting =
            file: pattern:
            let
              found = builtins.match pattern (builtins.readFile file);
            in
            if found == null then throw "nothing matches ${pattern} in ${toString file}" else builtins.head found;
          version = setting ./app/build.gradle ".*versionName \"([^\"]+)\".*";
          versionCode = setting ./app/build.gradle ".*versionCode ([0-9]+).*";
          minSdk = setting ./gradle.properties ".*minSdkVersion=([0-9]+).*";
          targetSdk = setting ./gradle.properties ".*targetSdkVersion=([0-9]+).*";

          sdk =
            if s.isOndevice then
              {
                buildTools = "${s.ondeviceTools.buildTools}/build-tools/${buildToolsVersion}";
                androidJar = "${s.ondeviceTools.platform36}/android.jar";
                ndk = "${s.ondeviceTools.ndk}/libexec/android-ndk";
              }
            else
              {
                buildTools = "${s.android.androidsdk}/libexec/android-sdk/build-tools/${buildToolsVersion}";
                androidJar = "${s.android.androidsdk}/libexec/android-sdk/platforms/android-36/android.jar";
                ndk = "${s.android.androidsdk}/libexec/android-sdk/ndk-bundle";
              };
        in
        rec {
          # The release: the app and its split, unsigned, under result/apk/release/.
          default = s.pkgs.symlinkJoin {
            name = "nix-on-droid-app-${version}";
            paths = [
              app
              services
            ];
          };

          # What the terminal's programs and the system reach in the app (services/): a few
          # files, built without Gradle.
          services = s.pkgs.stdenvNoCC.mkDerivation {
            pname = "nix-on-droid-app-services";
            inherit version;
            src = ./services;
            nativeBuildInputs = [ s.jdk ];
            dontConfigure = true;
            dontFixup = true;
            buildPhase = ''
              runHook preBuild
              BUILD_TOOLS=${sdk.buildTools} ANDROID_JAR=${sdk.androidJar} NDK=${sdk.ndk} \
                VERSION_CODE=${versionCode} VERSION_NAME=${version} MIN_SDK=${minSdk} TARGET_SDK=${targetSdk} \
                bash ./build.sh services.apk
              runHook postBuild
            '';
            installPhase = ''
              runHook preInstall
              install -Dm0444 services.apk $out/apk/release/services.apk
              runHook postInstall
            '';
          };

          app = s.buildGradlePackage (
            {
              pname = "nix-on-droid-app";
              inherit version;
              # Without the split and the documentation, which this build does not read.
              src = lib.cleanSourceWith {
                src = lib.cleanSource ./.;
                filter = path: _type: path != toString ./services && !lib.hasSuffix ".md" path;
              };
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
                  preConfigure = s.ondevicePreConfigure;
                  # which: ndk-build validates $GNUMAKE via `which`, which is
                  # not in the sandbox PATH by default.
                  nativeBuildInputs = [
                    s.pkgs.which
                    s.pkgs.gnumake
                  ];
                  # Upstream's own env hook for android.ndkVersion (see
                  # app/build.gradle).  Currently a no-op — the repack's
                  # Pkg.Revision equals gradle.properties' ndkVersion — but it
                  # re-arms automatically if upstream drifts the property.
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
              # store path (see nix/ondevice-toolchain.nix), and stage through
              # a REAL directory — nix-on-droid's /tmp is emulated by the libc
              # translation and does not exist for bionic tools.  The default
              # is the root of this app; NIX_ON_DROID_REAL_ROOT names another.
              realRoot=''${NIX_ON_DROID_REAL_ROOT:-/data/data/a.x/files}
              bt="$realRoot${s.ondeviceTools.buildTools}/build-tools/${buildToolsVersion}"

              tmp=$(mktemp -d -p "$realRoot/tmp")
              trap 'rm -rf "$tmp"' EXIT
              cp "$in_apk" "$tmp/in.apk"
              "$bt/zipalign" -f -p 4 "$tmp/in.apk" "$tmp/aligned.apk"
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
                # The root of this app, unless NIX_ON_DROID_REAL_ROOT names another.
                realRoot=''${NIX_ON_DROID_REAL_ROOT:-/data/data/a.x/files}
                sdk="$HOME/.cache/nix-on-droid-app/android-sdk"
                # Keyed on the toolchain store paths: recompose only when they
                # change.  build-tools and the platform are real copies, not
                # symlinks — AGP's SDK discovery does not follow directory
                # symlinks (see ondevicePreConfigure).
                stamp="${s.ondeviceTools.buildTools} ${s.ondeviceTools.platform36} ${s.ondeviceTools.ndk}"
                if [ "$(cat "$sdk/.composed" 2>/dev/null)" != "$stamp" ]; then
                  rm -rf "$sdk"
                  mkdir -p "$sdk/licenses" "$sdk/platforms" "$sdk/build-tools" "$sdk/ndk"
                  printf '\n8933bad161af4178b1185d1a37fbf41ea5269c55\nd56f5187479451eabf01fb78af6dfcb131a6481e\n24333f8a63b6825ea9c5514f83c2829b004d1fee\n' \
                    > "$sdk/licenses/android-sdk-license"
                  cp -a "${s.ondeviceTools.platform36}" "$sdk/platforms/android-36"
                  cp -a "${s.ondeviceTools.buildTools}/build-tools/${buildToolsVersion}" "$sdk/build-tools/${buildToolsVersion}"
                  ln -s "$realRoot${s.ondeviceTools.ndk}/libexec/android-ndk" "$sdk/ndk/${s.ondeviceTools.ndk.ndkVersion}"
                  echo "$stamp" > "$sdk/.composed"
                fi
                if [ -f settings.gradle ]; then
                  echo "sdk.dir=$sdk" > local.properties
                fi
                export GRADLE_OPTS="''${GRADLE_OPTS:-} -Dorg.gradle.project.android.aapt2FromMavenOverride=$sdk/build-tools/${buildToolsVersion}/aapt2"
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
