#!/usr/bin/env python3
"""Packages the Android build of UT3 into an APK, without Gradle.

    python android/build_apk.py --libs <dir with libmain.so, librexruntime.so,
                                        librexgpu-xenos.so> --output out/UT3.apk

Needs the Android SDK (build-tools, platform 34; ANDROID_SDK_ROOT or the default
location) and a JDK (JAVA_HOME, or Android Studio's bundled one). The APK is
signed with a debug key kept in out/android/debug.keystore unless --keystore is
given (release: --keystore, --ks-alias and --ks-pass-env). No game content goes into it: the app asks for the player's own disc.
"""
import argparse
import os
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
HERE = Path(__file__).resolve().parent
LIBS = ["libmain.so", "librexruntime.so", "librexgpu-xenos.so",
        "libhook_impl.so", "libmain_hook.so", "libfile_redirect_hook.so", "libgsl_alloc_hook.so"]
ICON = ROOT / "ios" / "icons" / "AppIcon1024.png"
ICON_SIZES = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}


def sdk_root():
    for var in ("ANDROID_SDK_ROOT", "ANDROID_HOME"):
        if os.environ.get(var):
            return Path(os.environ[var])
    return Path(os.environ["LOCALAPPDATA"]) / "Android" / "Sdk"


def jdk_bin():
    if os.environ.get("JAVA_HOME"):
        return Path(os.environ["JAVA_HOME"]) / "bin"
    studio = Path(os.environ.get("ProgramFiles", r"C:\Program Files")) / "Android" / "Android Studio" / "jbr" / "bin"
    if studio.exists():
        return studio
    sys.exit("No JDK: set JAVA_HOME")


def tool(path):
    for suffix in ("", ".exe", ".bat"):
        if Path(str(path) + suffix).exists():
            return str(Path(str(path) + suffix))
    sys.exit(f"missing tool: {path}")


def run(cmd, **kw):
    print("+", " ".join(str(c) for c in cmd))
    subprocess.run([str(c) for c in cmd], check=True, **kw)


def make_icons(res_dir):
    from PIL import Image
    image = Image.open(ICON).convert("RGBA")
    for density, size in ICON_SIZES.items():
        out = res_dir / f"mipmap-{density}"
        out.mkdir(parents=True, exist_ok=True)
        image.resize((size, size), Image.LANCZOS).save(out / "ic_launcher.png")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--libs", required=True, type=Path)
    parser.add_argument("--output", type=Path, default=ROOT / "out" / "UT3.apk")
    parser.add_argument("--keystore", type=Path)
    parser.add_argument("--version-name")
    parser.add_argument("--ks-alias", default="androiddebugkey")
    parser.add_argument("--ks-pass-env", help="environment variable holding the keystore password "
                        "(default: the debug password)")
    args = parser.parse_args()

    sdk = sdk_root()
    build_tools = sorted((sdk / "build-tools").iterdir())[-1]
    android_jar = sdk / "platforms" / "android-34" / "android.jar"
    jdk = jdk_bin()
    os.environ["JAVA_HOME"] = str(jdk.parent)  # d8 and apksigner are launcher scripts
    work = ROOT / "out" / "android"
    shutil.rmtree(work / "stage", ignore_errors=True)
    stage = work / "stage"
    classes = stage / "classes"
    res = stage / "res"
    classes.mkdir(parents=True)
    res.mkdir(parents=True)
    args.output.parent.mkdir(parents=True, exist_ok=True)

    # Java: the app's two activities and SDL's own (SDLActivity is the base class).
    sdl_java = ROOT / "sdk" / "thirdparty" / "sdl3" / "android-project" / "app" / "src" / "main" / "java"
    sources = sorted(str(p) for p in list((HERE / "java").rglob("*.java")) + list(sdl_java.rglob("*.java")))
    run([tool(jdk / "javac"), "-source", "8", "-target", "8", "-Xlint:-options", "-nowarn",
         "-classpath", android_jar, "-d", classes, *sources])
    # One jar instead of every class on the command line: Windows limits its length.
    classes_jar = stage / "classes.jar"
    run([tool(jdk / "jar"), "cf", classes_jar, "-C", classes, "."])
    run([tool(build_tools / "d8"), "--release", "--min-api", "28", "--lib", android_jar,
         "--output", stage, classes_jar])

    # Resources and manifest.
    make_icons(res)
    compiled = stage / "compiled"
    compiled.mkdir()
    res_files = sorted(str(p) for p in res.rglob("*.png"))
    run([tool(build_tools / "aapt2"), "compile", "-o", compiled, *res_files])
    base = stage / "base.apk"
    link = [tool(build_tools / "aapt2"), "link", "-o", base, "-I", android_jar,
            "--manifest", HERE / "AndroidManifest.xml", "--min-sdk-version", "28",
            "--target-sdk-version", "34", "--auto-add-overlay"]
    # The manifest carries no version: aapt2 only injects one where none is written.
    version_name = args.version_name or "0.1"
    link += ["--version-name", version_name]
    # 0.6.4 -> 604, so each release is an upgrade for Android and for update checkers.
    parts = (version_name.split("-")[0].split(".") + ["0", "0"])[:3]
    if all(x.isdigit() for x in parts):
        link += ["--version-code", str(int(parts[0]) * 10000 + int(parts[1]) * 100 + int(parts[2]))]
    link += [str(p) for p in sorted(compiled.glob("*.flat"))]
    run(link)

    # Add classes.dex and the native libraries.
    unsigned = stage / "unsigned.apk"
    with zipfile.ZipFile(base) as src, zipfile.ZipFile(unsigned, "w", zipfile.ZIP_DEFLATED) as dst:
        for item in src.infolist():
            dst.writestr(item, src.read(item.filename))
        dst.write(stage / "classes.dex", "classes.dex")
        for name in LIBS:
            lib = args.libs / name
            if not lib.exists():
                sys.exit(f"missing {lib}")
            dst.write(lib, f"lib/arm64-v8a/{name}")

    aligned = stage / "aligned.apk"
    run([tool(build_tools / "zipalign"), "-f", "-P", "16", "4", unsigned, aligned])

    keystore = args.keystore or work / "debug.keystore"
    if not keystore.exists():
        keystore.parent.mkdir(parents=True, exist_ok=True)
        run([tool(jdk / "keytool"), "-genkeypair", "-keystore", keystore, "-storepass", "android",
             "-keypass", "android", "-alias", "androiddebugkey", "-keyalg", "RSA", "-keysize", "2048",
             "-validity", "10000", "-dname", "CN=Android Debug,O=Android,C=US"])
    password = os.environ[args.ks_pass_env] if args.ks_pass_env else "android"
    os.environ["UT3_KS_PASS"] = password
    run([tool(build_tools / "apksigner"), "sign", "--ks", keystore, "--ks-pass", "env:UT3_KS_PASS",
         "--key-pass", "env:UT3_KS_PASS", "--ks-key-alias", args.ks_alias,
         "--min-sdk-version", "28", "--out", args.output, aligned])
    run([tool(build_tools / "apksigner"), "verify", "--verbose", args.output])
    print(f"\n{args.output}  ({args.output.stat().st_size / 1e6:.1f} MB)")


if __name__ == "__main__":
    main()
