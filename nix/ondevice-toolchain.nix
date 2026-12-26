# On-device (aarch64 Android) build toolchain for the nix-on-droid app.
#
# Google publishes no aarch64-Linux host SDK or NDK, and nixpkgs' androidenv
# only wraps Google's x86_64 prebuilts — so on aarch64-linux (i.e. building the
# app on the phone it targets) the flake swaps androidenv for these three
# derivations:
#
#   * buildTools — Android build-tools rebuilt for an aarch64 Android host, as
#     packaged by lzhiyong/termux-ndk.  The archive ships build-tools 37.0.0,
#     posed under build-tools/35.0.0 (via patched source.properties and
#     package.xml) to satisfy AGP 8.13.2's default build-tools;35.0.0 lookup
#     and keep x86_64 androidenv and aarch64 on the same buildToolsVersion.
#   * ndk — NDK r30 whose LLVM host toolchain is rebuilt from AOSP sources to
#     run on aarch64 Android (also lzhiyong/termux-ndk).  The host binaries are
#     bionic executables (/system/bin/linker64 or static): they bypass the
#     nix-on-droid libc path translation entirely and see the real filesystem.
#     Every path they receive must therefore be kernel-resolvable — which is
#     why the flake composes the SDK inside $NIX_BUILD_TOP (a real path on
#     nix-on-droid) and realifies the store symlinks; see ondevicePreConfigure
#     in flake.nix.  JITPACK_NDK_VERSION overrides gradle.properties'
#     ndkVersion with passthru.ndkVersion (30.0.16248370).
#   * platform36 — platforms;android-36 for compileSdkVersion=36, extracted
#     from the SAME lzhiyong SDK archive (it ships a complete platforms dir:
#     android.jar, source.properties, package.xml, framework.aidl).  Platform
#     packages are jars + metadata, no host binaries.
#
# Both lzhiyong archives are published as mutable release assets on fixed tags,
# so the pinned hashes are the real version identity.  The pins match the ones
# proven in the fleet config repo (common/pkgs/android-{sdk,ndk}-aarch64.nix);
# bump by re-running `nix store prefetch-file --json <url>`.
#
# Everything here is dontFixup on purpose: the ELFs are bionic (dynamic with
# interpreter /system/bin/linker64, or bionic-static), and nix fixup would
# rewrite them toward the store glibc and break them.
{
  lib,
  stdenvNoCC,
  fetchurl,
}:
let
  # One archive supplies both buildTools and platform36.
  sdkArchive = fetchurl {
    url = "https://github.com/lzhiyong/termux-ndk/releases/download/android-sdk/android-sdk-aarch64.tar.xz";
    sha256 = "8a23d2a10897ad74e34e10d7d2647ed450fad194d622b8b46e1ebd44557171ad";
  };
in
{
  buildTools = stdenvNoCC.mkDerivation {
    pname = "android-build-tools-aarch64";
    version = "37.0.0";

    src = sdkArchive;

    unpackPhase = ''
      runHook preUnpack
      tar -xJf "$src" android-sdk/build-tools
      runHook postUnpack
    '';

    dontFixup = true;

    installPhase = ''
      runHook preInstall

      bt=android-sdk/build-tools/37.0.0
      if [ ! -d "$bt" ]; then
        echo "ondevice-toolchain: $bt missing; archive layout changed" >&2
        find android-sdk -maxdepth 2 -type d >&2 || ls -1 >&2
        exit 1
      fi

      # Installed under 35.0.0, the default revision AGP 8.13.2 requests when
      # buildToolsVersion is unset in build.gradle.  Patch both metadata files:
      # AGP's direct loader reads source.properties, while lint's full sdklib
      # loader prefers package.xml.
      mkdir -p "$out/build-tools"
      cp -a "$bt" "$out/build-tools/35.0.0"
      chmod -R u+w "$out/build-tools/35.0.0"
      sed -i 's/^Pkg\.Revision=.*/Pkg.Revision=35.0.0/; s/^Pkg\.Revision = .*/Pkg.Revision = 35.0.0/' \
        "$out/build-tools/35.0.0/source.properties"
      grep -qE '^Pkg\.Revision ?= ?35\.0\.0$' "$out/build-tools/35.0.0/source.properties" || {
        echo "ondevice-toolchain: failed to patch source.properties Pkg.Revision" >&2
        cat "$out/build-tools/35.0.0/source.properties" >&2
        exit 1
      }
      if [ -f "$out/build-tools/35.0.0/package.xml" ]; then
        sed -i \
          -e 's|path="build-tools;37\.0\.0"|path="build-tools;35.0.0"|' \
          -e 's|<major>37</major><minor>0</minor><micro>0</micro>|<major>35</major><minor>0</minor><micro>0</micro>|' \
          "$out/build-tools/35.0.0/package.xml"
        grep -q 'path="build-tools;35\.0\.0"' "$out/build-tools/35.0.0/package.xml" || {
          echo "ondevice-toolchain: failed to patch package.xml manifest" >&2
          exit 1
        }
      fi

      runHook postInstall
    '';

    meta = {
      description = "Android build-tools 37.0.0 (posed as 35.0.0) for an aarch64 Android host (runs on-device)";
      homepage = "https://github.com/lzhiyong/termux-ndk";
      license = lib.licenses.asl20;
      sourceProvenance = with lib.sourceTypes; [ binaryNativeCode ];
      platforms = [ "aarch64-linux" ];
    };
  };

  ndk = stdenvNoCC.mkDerivation {
    pname = "android-ndk-aarch64";
    version = "r30";
    # AGP resolves the NDK by this Pkg.Revision (see passthru.ndkVersion below
    # and JITPACK_NDK_VERSION in the flake).

    src = fetchurl {
      url = "https://github.com/lzhiyong/termux-ndk/releases/download/android-ndk/android-ndk-r30-aarch64.tar.xz";
      sha256 = "b72c72f94583c5b4e717c82b383fe9daae60fd9fa76f50cc4e51ccc1c2d4c336";
    };

    unpackPhase = ''
      runHook preUnpack
      tar -xJf "$src"
      runHook postUnpack
    '';

    dontFixup = true;

    installPhase = ''
      runHook preInstall

      root=android-ndk-r30
      if [ ! -d "$root" ]; then
        echo "ondevice-toolchain: expected top-level '$root'; archive layout changed" >&2
        ls -1 >&2
        exit 1
      fi

      ver=$(sed -n 's/^Pkg\.Revision *= *//p' "$root/source.properties")
      if [ "$ver" != "30.0.16248370" ]; then
        echo "ondevice-toolchain: NDK Pkg.Revision is '$ver', expected 30.0.16248370 —" >&2
        echo "update passthru.ndkVersion and the flake's JITPACK_NDK_VERSION" >&2
        exit 1
      fi

      mkdir -p "$out/libexec"
      cp -a "$root" "$out/libexec/android-ndk"

      runHook postInstall
    '';

    passthru.ndkVersion = "30.0.16248370";

    meta = {
      description = "Android NDK r30 with an aarch64-Android host toolchain (runs on-device)";
      homepage = "https://github.com/lzhiyong/termux-ndk";
      license = lib.licenses.asl20;
      sourceProvenance = with lib.sourceTypes; [ binaryNativeCode ];
      platforms = [ "aarch64-linux" ];
    };
  };

  # $out is the platform directory itself, mounted as platforms/android-36 by
  # the flake's SDK composition.
  platform36 = stdenvNoCC.mkDerivation {
    pname = "android-platform";
    version = "36";

    src = sdkArchive;

    unpackPhase = ''
      runHook preUnpack
      tar -xJf "$src" android-sdk/platforms
      runHook postUnpack
    '';

    dontFixup = true;

    installPhase = ''
      runHook preInstall
      [ -f android-sdk/platforms/android-36/android.jar ] || {
        echo "ondevice-toolchain: platforms/android-36/android.jar missing; archive layout changed" >&2
        find android-sdk -maxdepth 2 -type d >&2 || ls -1 >&2
        exit 1
      }
      cp -a android-sdk/platforms/android-36 "$out"
      # Archive entries can carry group-writable modes, which nix rejects as
      # a suspicious output ("suspicious ownership or permission").
      chmod -R u+w,go-w "$out"
      runHook postInstall
    '';

    meta = {
      description = "Android SDK platform 36 (android.jar; architecture-independent)";
      homepage = "https://github.com/lzhiyong/termux-ndk";
      license = lib.licenses.unfree;
      platforms = lib.platforms.all;
    };
  };
}
