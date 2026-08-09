# On-device (aarch64 Android) build toolchain for the nix-on-droid app.
#
# Google publishes no aarch64-Linux host SDK or NDK, and nixpkgs' androidenv
# only wraps Google's x86_64 prebuilts — so on aarch64-linux (i.e. building the
# app on the phone it targets) the flake swaps androidenv for these three
# derivations:
#
#   * buildTools — Android build-tools rebuilt for an aarch64 Android host, as
#     packaged by lzhiyong/termux-ndk.  The archive carries build-tools 35.0.0;
#     it is installed as build-tools/30.0.3 with Pkg.Revision faked, because
#     AGP 7.4.2 hard-requires revision 30.0.3 and cannot sdkmanager-install it
#     here.  AGP only ever *executes* aapt2 (and aidl, unused by this project)
#     out of the build-tools directory — dexing, packaging and signing run
#     in-JVM — so a newer aapt2 posing as 30.0.3 is safe, and is the same trick
#     the x86_64 arm plays with aapt2FromMavenOverride.
#   * ndk — NDK r29 whose LLVM host toolchain is rebuilt from AOSP sources to
#     run on aarch64 Android (also lzhiyong/termux-ndk).  The host binaries are
#     STATICALLY linked bionic executables: they bypass the nix-on-droid libc
#     path translation entirely and see the real filesystem.  Every path they
#     receive must therefore be kernel-resolvable — which is why the flake
#     composes the SDK inside $NIX_BUILD_TOP (a real path on nix-on-droid) and
#     realifies the store symlinks; see mkOndevicePreBuild in flake.nix.
#   * platform30 — platforms;android-30 fetched straight from dl.google.com.
#     Platform packages are jars + metadata, no host binaries, so the official
#     archive works on any architecture.
#
# Both lzhiyong archives are published as mutable release assets on fixed tags,
# so the pinned hashes are the real version identity.  The pins match the ones
# already proven in the fleet config repo (common/pkgs/android-{sdk,ndk}-aarch64.nix);
# bump by re-running `nix store prefetch-file --json <url>`.
#
# Everything here is dontFixup on purpose: the ELFs are bionic (aapt2 — dynamic,
# interpreter /system/bin/linker64) or bionic-static (the NDK toolchain), and
# nix fixup would rewrite them toward the store glibc and break them.
{
  lib,
  stdenvNoCC,
  fetchurl,
  p7zip,
  unzip,
}:
{
  buildTools = stdenvNoCC.mkDerivation {
    pname = "android-build-tools-aarch64";
    # Real revision of the bundled tools; installed under the faked name 30.0.3.
    version = "35.0.0";

    src = fetchurl {
      url = "https://github.com/lzhiyong/termux-ndk/releases/download/android-sdk/android-sdk-aarch64.7z";
      hash = "sha256-WzU11FM/vXiO+XakzkwwUPGRUP6dC7CSJjBFMXxG9GM=";
    };

    nativeBuildInputs = [ p7zip ];

    unpackPhase = ''
      runHook preUnpack
      7z x -bd -bso0 "$src"
      runHook postUnpack
    '';

    dontFixup = true;

    installPhase = ''
      runHook preInstall

      bt=android-sdk/build-tools/35.0.0
      if [ ! -d "$bt" ]; then
        echo "ondevice-toolchain: $bt missing; archive layout changed" >&2
        find android-sdk -maxdepth 2 -type d >&2 || ls -1 >&2
        exit 1
      fi

      # Installed under the revision AGP 7.4.2 demands.  Only the metadata is
      # patched; the tools themselves stay byte-identical.  BOTH metadata
      # files matter: AGP's direct loading strategy reads source.properties,
      # but lint's full sdklib loader prefers the package.xml manifest the
      # archive ships — left as-is it registers the package as
      # "build-tools;35.0.0" and the 30.0.3 lookup fails ("Failed to find
      # Build Tools revision 30.0.3"), because sdklib's LEGACY parse cannot
      # validate a 30.x layout without dx, which 35.0.0 no longer ships.
      mkdir -p "$out/build-tools"
      cp -a "$bt" "$out/build-tools/30.0.3"
      chmod -R u+w "$out/build-tools/30.0.3"
      sed -i 's/^Pkg.Revision=.*/Pkg.Revision=30.0.3/' "$out/build-tools/30.0.3/source.properties"
      grep -q '^Pkg.Revision=30.0.3$' "$out/build-tools/30.0.3/source.properties" || {
        echo "ondevice-toolchain: failed to fake Pkg.Revision" >&2
        exit 1
      }
      if [ -f "$out/build-tools/30.0.3/package.xml" ]; then
        sed -i \
          -e 's|path="build-tools;35\.0\.0"|path="build-tools;30.0.3"|' \
          -e 's|<major>35</major><minor>0</minor><micro>0</micro>|<major>30</major><minor>0</minor><micro>3</micro>|' \
          "$out/build-tools/30.0.3/package.xml"
        grep -q 'path="build-tools;30\.0\.3"' "$out/build-tools/30.0.3/package.xml" || {
          echo "ondevice-toolchain: failed to fake the package.xml manifest" >&2
          exit 1
        }
      fi

      runHook postInstall
    '';

    meta = {
      description = "Android build-tools 35.0.0 for an aarch64 Android host, posing as 30.0.3 for AGP";
      homepage = "https://github.com/lzhiyong/termux-ndk";
      license = lib.licenses.asl20;
      sourceProvenance = with lib.sourceTypes; [ binaryNativeCode ];
      platforms = [ "aarch64-linux" ];
    };
  };

  ndk = stdenvNoCC.mkDerivation {
    pname = "android-ndk-aarch64";
    version = "r29";
    # AGP resolves the NDK by this Pkg.Revision (see meta.ndkVersion below and
    # JITPACK_NDK_VERSION in the flake).

    src = fetchurl {
      url = "https://github.com/lzhiyong/termux-ndk/releases/download/android-ndk/android-ndk-r29-aarch64.7z";
      hash = "sha256-IcpCN5l9psYB7abeSEGGCdbYMIsmxjFiCuV88foGxMc=";
    };

    nativeBuildInputs = [ p7zip ];

    unpackPhase = ''
      runHook preUnpack
      7z x -bd -bso0 "$src"
      runHook postUnpack
    '';

    dontFixup = true;

    installPhase = ''
      runHook preInstall

      root=android-ndk-r29
      if [ ! -d "$root" ]; then
        echo "ondevice-toolchain: expected top-level '$root'; archive layout changed" >&2
        ls -1 >&2
        exit 1
      fi

      ver=$(sed -n 's/^Pkg.Revision = //p' "$root/source.properties")
      if [ "$ver" != "29.0.14206865" ]; then
        echo "ondevice-toolchain: NDK Pkg.Revision is '$ver', expected 29.0.14206865 —" >&2
        echo "update passthru.ndkVersion and the flake's JITPACK_NDK_VERSION" >&2
        exit 1
      fi

      mkdir -p "$out/libexec"
      cp -a "$root" "$out/libexec/android-ndk"

      runHook postInstall
    '';

    passthru.ndkVersion = "29.0.14206865";

    meta = {
      description = "Android NDK r29 with an aarch64-Android host toolchain (runs on-device)";
      homepage = "https://github.com/lzhiyong/termux-ndk";
      license = lib.licenses.asl20;
      sourceProvenance = with lib.sourceTypes; [ binaryNativeCode ];
      platforms = [ "aarch64-linux" ];
    };
  };

  platform30 = stdenvNoCC.mkDerivation {
    pname = "android-platform";
    version = "30-r03";

    src = fetchurl {
      url = "https://dl.google.com/android/repository/platform-30_r03.zip";
      hash = "sha256-8/W3V0Tb9u5u0+gXSnHlE7/uUC0Lw0Y+qX5Re/9o2E4=";
    };

    nativeBuildInputs = [ unzip ];

    # The zip's top-level directory is the marketing name (android-11); $out is
    # the platform directory itself, mounted as platforms/android-30 by the flake.
    unpackPhase = ''
      runHook preUnpack
      unzip -q "$src"
      runHook postUnpack
    '';

    dontFixup = true;

    installPhase = ''
      runHook preInstall
      [ -f android-11/android.jar ] || {
        echo "ondevice-toolchain: android-11/android.jar missing; zip layout changed" >&2
        exit 1
      }
      cp -a android-11 "$out"
      # The zip carries group-writable modes, which nix rejects as a
      # suspicious output ("suspicious ownership or permission").
      chmod -R u+w,go-w "$out"
      runHook postInstall
    '';

    meta = {
      description = "Android SDK platform 30 (android.jar; architecture-independent)";
      homepage = "https://developer.android.com";
      license = lib.licenses.unfree;
      platforms = lib.platforms.all;
    };
  };
}
