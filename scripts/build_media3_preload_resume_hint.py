#!/usr/bin/env python3
"""Rebuild media3-exoplayer with VOD next-episode preload resume-position hint support.

Reads the *current* committed aar/sources (which already include all prior cumulative patches),
applies an exact-source rewrite to MediaPeriodQueue.java only, recompiles just that class, repacks
classes.jar/aar/sources.jar, and refreshes checksums + media-lock metadata.
"""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[1]
VERSION = "1.11.0-alpha01-fongmi"
NAME = "media3-exoplayer-" + VERSION
REL = Path("third_party/maven/androidx/media3/media3-exoplayer") / VERSION
JAVA = "androidx/media3/exoplayer/MediaPeriodQueue.java"
AUDIT_SOURCE = "third_party/patches/media3-exo-preload-resume-hint.MediaPeriodQueue.java.txt"
# Expected sha256 of the current (pre-patch) committed artifacts. Updated after --install.
EXPECTED_AAR = "3d39e1ea13bb545c436724a19ca5b7e7a1470fbfdaa8b703d9b61617fc79b6aa"
HINT_KEY = "__vod_preload_start_ms__"

OLD_IMPORTS = """import static java.lang.annotation.ElementType.TYPE_USE;

import android.os.Handler;
import android.util.Pair;"""
NEW_IMPORTS = """import static java.lang.annotation.ElementType.TYPE_USE;

import android.os.Bundle;
import android.os.Handler;
import android.util.Pair;"""

OLD_IMPORT_UTIL = """import androidx.media3.common.util.HandlerWrapper;
import androidx.media3.common.util.NullableType;"""
NEW_IMPORT_UTIL = """import androidx.media3.common.util.HandlerWrapper;
import androidx.media3.common.util.NullableType;
import androidx.media3.common.util.Util;"""

OLD_METHOD = """  @Nullable
  private Pair<Object, Long> getDefaultPeriodPositionOfNextWindow(
      Timeline timeline, Object periodUid) {
    int nextWindowIndex =
        timeline.getNextWindowIndex(
            timeline.getPeriodByUid(periodUid, period).windowIndex, repeatMode, shuffleModeEnabled);
    return nextWindowIndex != C.INDEX_UNSET
        ? timeline.getPeriodPositionUs(
            window, period, nextWindowIndex, /* windowPositionUs= */ C.TIME_UNSET)
        : null;
  }"""

NEW_METHOD = """  @Nullable
  private Pair<Object, Long> getDefaultPeriodPositionOfNextWindow(
      Timeline timeline, Object periodUid) {
    int nextWindowIndex =
        timeline.getNextWindowIndex(
            timeline.getPeriodByUid(periodUid, period).windowIndex, repeatMode, shuffleModeEnabled);
    Pair<Object, Long> defaultPosition =
        nextWindowIndex != C.INDEX_UNSET
            ? timeline.getPeriodPositionUs(
                window, period, nextWindowIndex, /* windowPositionUs= */ C.TIME_UNSET)
            : null;
    if (defaultPosition == null) {
      return null;
    }
    // VOD seamless next-episode preload: honor an explicit resume-position hint carried in the
    // successor MediaItem's requestMetadata extras. This only changes the *preload* start
    // position (used by ExoPlayerImplInternal.maybeContinuePreloading) and never touches the
    // actual playback timeline or seek targets.
    Bundle extras =
        timeline.getWindow(nextWindowIndex, /* window= */ window).mediaItem.requestMetadata.extras;
    long resumeMs = extras == null ? 0L : extras.getLong("%s", 0L);
    return resumeMs > 0 ? Pair.create(defaultPosition.first, Util.msToUs(resumeMs)) : defaultPosition;
  }""" % HINT_KEY


def digest(data, algorithm="sha256"):
    return hashlib.new(algorithm, data).hexdigest()


def repack(data, updates):
    output = io.BytesIO()
    with zipfile.ZipFile(io.BytesIO(data)) as source, zipfile.ZipFile(output, "w", zipfile.ZIP_DEFLATED) as target:
        for info in source.infolist():
            target.writestr(info, updates.pop(info.filename, source.read(info.filename)))
        for name, content in sorted(updates.items()):
            info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 1, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            target.writestr(info, content)
    return output.getvalue()


def rewrite(src_text):
    for old, new, label in ((OLD_IMPORTS, NEW_IMPORTS, "imports(Bundle)"),
                            (OLD_IMPORT_UTIL, NEW_IMPORT_UTIL, "imports(Util)"),
                            (OLD_METHOD, NEW_METHOD, "getDefaultPeriodPositionOfNextWindow")):
        count = src_text.count(old)
        if count != 1:
            raise ValueError("Expected exactly one %s anchor, found %d" % (label, count))
        src_text = src_text.replace(old, new)
    return src_text


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--install", action="store_true")
    parser.add_argument("--force", action="store_true", help="Allow unexpected pre-patch aar hash")
    parser.add_argument("--work-dir", type=Path, default=ROOT / "build/media3-preload-resume-hint")
    parser.add_argument("--gradle-cache", type=Path, default=Path(os.environ.get("GRADLE_USER_HOME", str(Path.home() / ".gradle"))) / "caches/modules-2/files-2.1")
    args = parser.parse_args()
    work = args.work_dir.resolve()
    work.mkdir(parents=True, exist_ok=True)

    aar_path = ROOT / REL / (NAME + ".aar")
    sources_path = ROOT / REL / (NAME + "-sources.jar")
    original_aar = aar_path.read_bytes()
    original_sources = sources_path.read_bytes()
    if digest(original_aar) != EXPECTED_AAR and not args.force:
        raise ValueError("Unexpected current aar hash: " + digest(original_aar))

    with zipfile.ZipFile(io.BytesIO(original_sources)) as archive:
        original_java = archive.read(JAVA).decode("utf-8")
    # Idempotent: if the source already carries the hint key, it is patched already.
    patched_java = original_java if HINT_KEY in original_java else rewrite(original_java)

    # Build compile classpath from current aar jars + compiler deps.
    classpath = []
    for module in ["common", "container", "datasource", "database", "decoder", "extractor", "exoplayer"]:
        artifact = "media3-" + module
        aar = original_aar if module == "exoplayer" else (ROOT / "third_party/maven/androidx/media3" / artifact / VERSION / (artifact + "-" + VERSION + ".aar")).read_bytes()
        with zipfile.ZipFile(io.BytesIO(aar)) as archive:
            jar = work / (artifact + ".jar")
            jar.write_bytes(archive.read("classes.jar"))
            classpath.append(jar)
    for name in ["guava-33.6.0-android.jar", "checker-qual-3.43.0.jar", "annotation-jvm-1.9.1.jar", "error_prone_annotations-2.48.0.jar", "kotlin-stdlib-2.2.10.jar", "j2objc-annotations-3.0.0.jar"]:
        matches = list(args.gradle_cache.glob("**/" + name))
        if len(matches) != 1:
            raise ValueError("Resolve exact compiler dependency: " + name)
        classpath.append(matches[0])

    local_props = ROOT / "local.properties"
    sdk_dir = None
    if local_props.exists():
        for line in local_props.read_text().splitlines():
            if line.strip().startswith("sdk.dir="):
                sdk_dir = line.strip().split("=", 1)[1].strip()
                break
    android_home = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or sdk_dir or "/opt/android-sdk")
    android_jar = android_home / "platforms/android-36/android.jar"
    if not android_jar.exists():
        platforms = sorted((android_home / "platforms").glob("android-*/android.jar"))
        if not platforms:
            raise ValueError("No android.jar under " + str(android_home / "platforms"))
        android_jar = platforms[-1]
    classpath.append(android_jar)

    java_home = Path(os.environ.get("JAVA_HOME") or "/usr/lib/jvm/java-21-openjdk-amd64")
    javac = java_home / "bin/javac"
    if not javac.exists():
        javac = Path("/bin/javac")

    compiler_src = work / "compiler" / JAVA
    compiler_src.parent.mkdir(parents=True, exist_ok=True)
    content = patched_java.replace("@MediaPeriodQueue.UpdatePeriodQueueResult", "")
    compiler_src.write_text(content)

    classes = work / "classes"
    classes.mkdir(exist_ok=True)
    subprocess.run([str(javac), "-J-Duser.language=en", "-encoding", "UTF-8", "-g", "--release", "8",
                    "-proc:none", "-Xlint:-classfile,-options", "-classpath", os.pathsep.join(map(str, classpath)),
                    "-d", str(classes), str(compiler_src)], check=True)

    updates = {p.relative_to(classes).as_posix(): p.read_bytes() for p in classes.rglob("*.class")}
    prefix = JAVA[:-5]
    if any(not (name == prefix + ".class" or name.startswith(prefix + "$")) for name in updates):
        raise ValueError("Compiler escaped single-class boundary: " + repr(sorted(updates)))

    with zipfile.ZipFile(io.BytesIO(original_aar)) as archive:
        old_classes = archive.read("classes.jar")
    new_classes = repack(old_classes, updates.copy())
    preserved = 0
    with zipfile.ZipFile(io.BytesIO(old_classes)) as old, zipfile.ZipFile(io.BytesIO(new_classes)) as new:
        for name in old.namelist():
            if name not in updates and old.read(name) != new.read(name):
                raise ValueError("Unrelated class changed: " + name)
            preserved += 1

    aar = repack(original_aar, {"classes.jar": new_classes})
    sources = repack(original_sources, {JAVA: patched_java.encode("utf-8")})
    outputs = {NAME + ".aar": aar, NAME + "-sources.jar": sources}

    module_path = ROOT / REL / (NAME + ".module")
    metadata = json.loads(module_path.read_text())
    for variant in metadata["variants"]:
        for entry in variant.get("files", []):
            if entry["name"] in outputs:
                data = outputs[entry["name"]]
                entry["size"] = len(data)
                for algorithm in ["md5", "sha1", "sha256", "sha512"]:
                    entry[algorithm] = digest(data, algorithm)
    outputs[NAME + ".module"] = (json.dumps(metadata, indent=2) + "\n").encode()

    destination = ROOT / REL if args.install else work / "artifacts"
    destination.mkdir(parents=True, exist_ok=True)
    for name, content in outputs.items():
        (destination / name).write_bytes(content)
        for algorithm in ["md5", "sha1", "sha256", "sha512"]:
            (destination / (name + "." + algorithm)).write_text(digest(content, algorithm))

    audit = ROOT / AUDIT_SOURCE
    audit.parent.mkdir(parents=True, exist_ok=True)
    audit.write_text(patched_java)

    if args.install:
        lock_path = ROOT / "third_party/media-lock.json"
        lock = json.loads(lock_path.read_text())
        patches = lock["fongmi_media"]["patches"]
        patches[:] = [p for p in patches if p["path"] != AUDIT_SOURCE]
        patches.append({"path": AUDIT_SOURCE, "sha256": digest(patched_java.encode("utf-8"))})
        for override in lock["fongmi_media"]["artifact_overrides"]:
            if override["coordinate"] == "androidx.media3:media3-exoplayer:" + VERSION:
                override["aar_sha256"] = digest(aar)
                override["sources_sha256"] = digest(sources)
                override["reason"] = "Committed local baseline including all prior patches plus next-episode preload resume-position hint"
        lock_path.write_text(json.dumps(lock, indent=2, ensure_ascii=False) + "\n")

    print(json.dumps({"aar_sha256": digest(aar), "sources_sha256": digest(sources),
                      "classes": sorted(updates), "preserved_classes": preserved,
                      "android_jar": str(android_jar), "javac": str(javac)}, indent=2))


if __name__ == "__main__":
    main()