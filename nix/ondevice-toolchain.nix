# On-device (aarch64 Android) build toolchain for the nix-on-droid app.
#
# Google publishes no aarch64-Linux host SDK or NDK, and nixpkgs' androidenv
# only wraps Google's x86_64 prebuilts — so on aarch64-linux (i.e. building the
# app on the phone it targets) the flake swaps androidenv for these three
# derivations:
#
#   * buildTools — Android build-tools rebuilt for an aarch64 Android host, as
#     packaged by lzhiyong/termux-ndk.  The archive carries build-tools 35.0.0,
#     which is exactly AGP 8.13.2's default (and minimum) revision, so it is
#     installed verbatim — no metadata faking.  (Under the previous AGP 7.4.2
#     it had to pose as 30.0.3 via patched source.properties AND package.xml;
#     if a future AGP bump ever outruns lzhiyong's shipped revision, resurrect
#     that trick from the git history of this file.)
#   * ndk — NDK r29 whose LLVM host toolchain is rebuilt from AOSP sources to
#     run on aarch64 Android (also lzhiyong/termux-ndk).  The host binaries are
#     STATICALLY linked bionic executables: they bypass the nix-on-droid libc
#     path translation entirely and see the real filesystem.  Every path they
#     receive must therefore be kernel-resolvable — which is why the flake
#     composes the SDK inside $NIX_BUILD_TOP (a real path on nix-on-droid) and
#     realifies the store symlinks; see ondevicePreConfigure in flake.nix.
#     Its Pkg.Revision 29.0.14206865 now equals upstream gradle.properties'
#     ndkVersion exactly.
#   * platform36 — platforms;android-36 for compileSdkVersion=36, extracted
#     from the SAME lzhiyong SDK archive (it ships a complete platforms dir:
#     android.jar, source.properties, package.xml, framework.aidl).  Platform
#     packages are jars + metadata, no host binaries.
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
}:
let
  # One archive supplies both buildTools and platform36.
  sdkArchive = fetchurl {
    url = "https://github.com/lzhiyong/termux-ndk/releases/download/android-sdk/android-sdk-aarch64.7z";
    hash = "sha256-WzU11FM/vXiO+XakzkwwUPGRUP6dC7CSJjBFMXxG9GM=";
  };
in
{
  buildTools = stdenvNoCC.mkDerivation {
    pname = "android-build-tools-aarch64";
    # The archive's genuine revision, == AGP 8.13.2's default/min build-tools.
    version = "35.0.0";

    src = sdkArchive;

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

      # Verbatim: source.properties and package.xml are the genuine 35.0.0
      # metadata, which is what both AGP's direct loader and lint's full
      # sdklib loader now expect.
      mkdir -p "$out/build-tools"
      cp -a "$bt" "$out/build-tools/35.0.0"

      runHook postInstall
    '';

    meta = {
      description = "Android build-tools 35.0.0 for an aarch64 Android host (runs on-device)";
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

  # $out is the platform directory itself, mounted as platforms/android-36 by
  # the flake's SDK composition.
  platform36 = stdenvNoCC.mkDerivation {
    pname = "android-platform";
    version = "36";

    src = sdkArchive;

    nativeBuildInputs = [ p7zip ];

    unpackPhase = ''
      runHook preUnpack
      7z x -bd -bso0 "$src" android-sdk/platforms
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
