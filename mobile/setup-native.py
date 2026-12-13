import os
import sys
import shutil
import re

BASE_DIR = os.path.dirname(os.path.abspath(__file__))

# Android Auto: araç ekranındaki düğmeler için beyaz vektör simgeler (Material ikon yolları)
CAR_ICONS = {
    "mt_car_play": ("#FFFFFFFF", "M8,5v14l11,-7z"),
    "mt_car_pause": ("#FFFFFFFF", "M6,19h4V5H6v14zM14,5v14h4V5h-4z"),
    "mt_car_rewind": ("#FFFFFFFF", "M11,18V6l-8.5,6 8.5,6zM11.5,12l8.5,6V6l-8.5,6z"),
    "mt_car_forward": ("#FFFFFFFF", "M4,18l8.5,-6L4,6v12zM13,6v12l8.5,-6L13,6z"),
    "mt_car_next": ("#FFFFFFFF", "M6,18l8.5,-6L6,6v12zM16,6v12h2V6h-2z"),
    "mt_car_list": ("#FFFFFFFF", "M3,13h2v-2H3v2zM3,17h2v-2H3v2zM3,9h2V7H3v2zM7,13h14v-2H7v2zM7,17h14v-2H7v2zM7,7v2h14V7H7z"),
    "mt_car_permission": ("#FFFFFFFF", "M12,2C8.13,2 5,5.13 5,9c0,5.25 7,13 7,13s7,-7.75 7,-13c0,-3.87 -3.13,-7 -7,-7zM12,11.5c-1.38,0 -2.5,-1.12 -2.5,-2.5s1.12,-2.5 2.5,-2.5 2.5,1.12 2.5,2.5 -1.12,2.5 -2.5,2.5z"),
    "mt_car_shuffle": ("#80FFFFFF", "M10.59,9.17L5.41,4 4,5.41l5.17,5.17 1.42,-1.41zM14.5,4l2.04,2.04L4,18.59 5.41,20 17.96,7.46 20,9.5V4h-5.5zM14.83,13.41l-1.41,1.41 3.13,3.13L14.5,20H20v-5.5l-2.04,2.04 -3.13,-3.13z"),
    "mt_car_shuffle_on": ("#FFFFFFFF", "M10.59,9.17L5.41,4 4,5.41l5.17,5.17 1.42,-1.41zM14.5,4l2.04,2.04L4,18.59 5.41,20 17.96,7.46 20,9.5V4h-5.5zM14.83,13.41l-1.41,1.41 3.13,3.13L14.5,20H20v-5.5l-2.04,2.04 -3.13,-3.13z"),
    "mt_car_repeat": ("#80FFFFFF", "M7,7h10v3l4,-4 -4,-4v3H5v6h2V7zM17,17H7v-3l-4,4 4,4v-3h12v-6h-2v4z"),
    "mt_car_repeat_on": ("#FFFFFFFF", "M7,7h10v3l4,-4 -4,-4v3H5v6h2V7zM17,17H7v-3l-4,4 4,4v-3h12v-6h-2v4z"),
    "mt_car_repeat_one": ("#FFFFFFFF", "M7,7h10v3l4,-4 -4,-4v3H5v6h2V7zM17,17H7v-3l-4,4 4,4v-3h12v-6h-2v4zM13,15V9h-1l-2,1v1h1.5v4H13z"),
    "mt_car_replay10": ("#FFFFFFFF", "M12,5V1L7,6l5,5V7c3.31,0 6,2.69 6,6s-2.69,6 -6,6 -6,-2.69 -6,-6H4c0,4.42 3.58,8 8,8s8,-3.58 8,-8 -3.58,-8 -8,-8z"),
    "mt_car_forward10": ("#FFFFFFFF", "M12,5V1l5,5 -5,5V7c-3.31,0 -6,2.69 -6,6s2.69,6 6,6 6,-2.69 6,-6h2c0,4.42 -3.58,8 -8,8s-8,-3.58 -8,-8 3.58,-8 8,-8z"),
    "mt_car_eq": ("#80FFFFFF", "M10,20h4V4h-4v16zM4,20h4v-8H4v8zM16,9v11h4V9h-4z"),
    "mt_car_eq_on": ("#FFFF9B45", "M10,20h4V4h-4v16zM4,20h4v-8H4v8zM16,9v11h4V9h-4z"),
}

# Gece temasında açık düğmeler turuncu, gündüz temasında uygulamanın yeşili (#176B46 araçta okunsun diye açılmış ton).
CAR_ON_ICONS = ["mt_car_shuffle_on", "mt_car_repeat_on", "mt_car_repeat_one", "mt_car_eq_on"]
for _name in CAR_ON_ICONS:
    _path = CAR_ICONS[_name][1]
    CAR_ICONS[_name] = ("#FFFF9B45", _path)
    CAR_ICONS[_name + "_day"] = ("#FF3DBE7E", _path)

# Android Auto: müzik servisi, park halinde video ekranı ve kapak sağlayıcısı
CAR_MANIFEST_BLOCK = """    <!-- mediatoolkit:begin -->
    <service
      android:name=".nativemodules.MusicPlayerService"
      android:enabled="true"
      android:exported="true"
      android:foregroundServiceType="mediaPlayback">
      <intent-filter>
        <action android:name="android.media.browse.MediaBrowserService" />
      </intent-filter>
    </service>
    <service
      android:name=".nativemodules.VideoCarAppService"
      android:exported="true">
      <intent-filter>
        <action android:name="androidx.car.app.CarAppService" />
        <category android:name="androidx.car.app.category.NAVIGATION" />
      </intent-filter>
    </service>
    <provider
      android:name="androidx.core.content.FileProvider"
      android:authorities="${applicationId}.mediatoolkit.provider"
      android:exported="false"
      android:grantUriPermissions="true">
      <meta-data
        android:name="android.support.FILE_PROVIDER_PATHS"
        android:resource="@xml/mediatoolkit_file_paths" />
    </provider>
    <provider
      android:name=".nativemodules.CarArtProvider"
      android:authorities="${applicationId}.carart"
      android:exported="true" />
    <meta-data
      android:name="com.google.android.gms.car.application"
      android:resource="@xml/automotive_app_desc" />
    <meta-data
      android:name="androidx.car.app.minCarApiLevel"
      android:value="3" />
    <!-- mediatoolkit:end -->
  </application>"""


def write_car_resources(res_dir):
    xml_dir = os.path.join(res_dir, "xml")
    os.makedirs(xml_dir, exist_ok=True)
    with open(os.path.join(xml_dir, "automotive_app_desc.xml"), "w", encoding="utf-8") as f:
        f.write("""<?xml version="1.0" encoding="utf-8"?>
<automotiveApp>
    <uses name="media" />
    <uses name="template" />
</automotiveApp>
""")
    drawable_dir = os.path.join(res_dir, "drawable")
    os.makedirs(drawable_dir, exist_ok=True)
    for name, (color, path) in CAR_ICONS.items():
        with open(os.path.join(drawable_dir, f"{name}.xml"), "w", encoding="utf-8") as f:
            f.write(f"""<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="48dp" android:height="48dp"
    android:viewportWidth="24" android:viewportHeight="24">
    <path android:fillColor="{color}" android:pathData="{path}" />
</vector>
""")
    print("Wrote Android Auto resources (automotive_app_desc.xml + car icons)")
ANDROID_DIR = os.path.join(BASE_DIR, "android")
NATIVE_SRC = os.path.join(BASE_DIR, "native-android", "src", "main", "java", "com", "erenakgul02", "mobilmediatoolkit", "nativemodules")
TARGET_DIR = os.path.join(ANDROID_DIR, "app", "src", "main", "java", "com", "erenakgul02", "mobilmediatoolkit", "nativemodules")

def setup_native():
    if not os.path.exists(ANDROID_DIR):
        print("Android directory not found, skipping native injection.")
        return

    # 1. Copy Kotlin native module files
    os.makedirs(TARGET_DIR, exist_ok=True)
    if os.path.exists(NATIVE_SRC):
        for fname in os.listdir(NATIVE_SRC):
            src_file = os.path.join(NATIVE_SRC, fname)
            dst_file = os.path.join(TARGET_DIR, fname)
            if os.path.isfile(src_file):
                shutil.copy2(src_file, dst_file)
                print(f"Copied {fname} -> {dst_file}")

    # 2. Update gradle.properties (compressed native libs for lightweight ~15-20MB APK)
    gradle_props = os.path.join(ANDROID_DIR, "gradle.properties")
    if os.path.exists(gradle_props):
        with open(gradle_props, "r", encoding="utf-8") as f:
            props = f.read()

        if "expo.useLegacyPackaging=" in props:
            props = re.sub(r"expo\.useLegacyPackaging=.*", "expo.useLegacyPackaging=false", props)
        else:
            props += "\nexpo.useLegacyPackaging=false\n"

        if "android.enableMinifyInReleaseBuilds=" in props:
            props = re.sub(r"android\.enableMinifyInReleaseBuilds=.*", "android.enableMinifyInReleaseBuilds=false", props)
        else:
            props += "\nandroid.enableMinifyInReleaseBuilds=false\n"

        # Exclude duplicate META-INF files coming from NewPipeExtractor / jsoup / rhino
        excludes_Line = "android.packagingOptions.excludes=META-INF/README.md,META-INF/CHANGES,META-INF/COPYRIGHT,META-INF/DEPENDENCIES,META-INF/INDEX.LIST,META-INF/LICENSE,META-INF/LICENSE.txt,META-INF/NOTICE,META-INF/NOTICE.txt"
        if "android.packagingOptions.excludes=" not in props:
            props += f"\n{excludes_Line}\n"

        with open(gradle_props, "w", encoding="utf-8") as f:
            f.write(props)
        print("Updated gradle.properties (useLegacyPackaging=false, minification=false, packaging excludes)")

    # 3. Add JitPack repository to root build.gradle and settings.gradle
    root_gradle = os.path.join(ANDROID_DIR, "build.gradle")
    if os.path.exists(root_gradle):
        with open(root_gradle, "r", encoding="utf-8") as f:
            rg = f.read()
        if "jitpack.io" not in rg:
            rg = rg.replace(
                "allprojects {\n  repositories {",
                "allprojects {\n  repositories {\n    maven { url 'https://www.jitpack.io' }"
            )
            if "jitpack.io" not in rg and "mavenCentral()" in rg:
                rg = rg.replace("mavenCentral()", "mavenCentral()\n        maven { url 'https://www.jitpack.io' }")
            with open(root_gradle, "w", encoding="utf-8") as f:
                f.write(rg)
            print("Added JitPack repository to android/build.gradle")

    settings_gradle = os.path.join(ANDROID_DIR, "settings.gradle")
    if os.path.exists(settings_gradle):
        with open(settings_gradle, "r", encoding="utf-8") as f:
            sg = f.read()
        if "jitpack.io" not in sg and "repositories {" in sg:
            sg = sg.replace("repositories {", "repositories {\n        maven { url 'https://www.jitpack.io' }")
            with open(settings_gradle, "w", encoding="utf-8") as f:
                f.write(sg)
            print("Added JitPack repository to android/settings.gradle")

    # 4. Update app/src/main/AndroidManifest.xml
    manifest_path = os.path.join(ANDROID_DIR, "app", "src", "main", "AndroidManifest.xml")
    if os.path.exists(manifest_path):
        with open(manifest_path, "r", encoding="utf-8") as f:
            manifest = f.read()

        # Add permissions required for background audio playback & media notifications
        required_perms = [
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK",
            "android.permission.WAKE_LOCK",
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.MODIFY_AUDIO_SETTINGS",
            "android.permission.WRITE_SETTINGS",
            # Android Auto: park halinde video ekranı ve park kilidi (araç hızı, yoksa GPS hızı)
            "androidx.car.app.NAVIGATION_TEMPLATES",
            "androidx.car.app.ACCESS_SURFACE",
            "com.google.android.gms.permission.CAR_SPEED",
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.ACCESS_COARSE_LOCATION",
        ]
        for perm in required_perms:
            if perm not in manifest:
                manifest = manifest.replace(
                    "<application",
                    f'  <uses-permission android:name="{perm}" />\n  <application',
                    1
                )

        app_tag_match = re.search(r"<application\b([^>]*)>", manifest)
        if app_tag_match:
            attrs = app_tag_match.group(1)
            new_attrs = attrs
            if 'android:usesCleartextTraffic=' in new_attrs:
                new_attrs = re.sub(r'android:usesCleartextTraffic="[^"]*"', 'android:usesCleartextTraffic="false"', new_attrs)
            else:
                new_attrs += ' android:usesCleartextTraffic="false"'
            if 'android:requestLegacyExternalStorage=' not in new_attrs:
                new_attrs += ' android:requestLegacyExternalStorage="true"'

            manifest = manifest[:app_tag_match.start(1)] + new_attrs + manifest[app_tag_match.end(1):]

        # Create res/xml/mediatoolkit_file_paths.xml restricted strictly to MediaToolkit & Ringtones directories (no <root-path>)
        xml_dir = os.path.join(ANDROID_DIR, "app", "src", "main", "res", "xml")
        os.makedirs(xml_dir, exist_ok=True)
        file_paths_xml = os.path.join(xml_dir, "mediatoolkit_file_paths.xml")
        with open(file_paths_xml, "w", encoding="utf-8") as xf:
            xf.write("""<?xml version="1.0" encoding="utf-8"?>
<paths xmlns:android="http://schemas.android.com/apk/res/android">
    <external-path name="mediatoolkit_downloads" path="Download/MediaToolkit" />
    <external-path name="mediatoolkit_ringtones" path="Ringtones" />
    <external-files-path name="app_external_files" path="." />
    <files-path name="internal_files" path="MediaToolkit" />
    <cache-path name="cache_files" path="." />
</paths>
""")

        write_car_resources(os.path.join(ANDROID_DIR, "app", "src", "main", "res"))

        # Register MusicPlayerService (Android Auto media library), the parked video car screen,
        # the MediaToolkit FileProvider and the car artwork provider. Older blocks are replaced on re-run.
        manifest = re.sub(r"\s*<!-- mediatoolkit:begin -->.*?<!-- mediatoolkit:end -->", "", manifest, flags=re.DOTALL)
        manifest = re.sub(
            r'\s*<service\s+android:name="\.nativemodules\.MusicPlayerService".*?</provider>',
            "", manifest, flags=re.DOTALL)
        if "</application>" in manifest:
            manifest = manifest.replace("</application>", "\n" + CAR_MANIFEST_BLOCK, 1)

        with open(manifest_path, "w", encoding="utf-8") as f:
            f.write(manifest)
        print("Updated AndroidManifest.xml (permissions + MusicPlayerService + Android Auto + providers)")

    # 5. Update app/proguard-rules.pro
    proguard_path = os.path.join(ANDROID_DIR, "app", "proguard-rules.pro")
    if os.path.exists(proguard_path):
        with open(proguard_path, "r", encoding="utf-8") as f:
            proguard = f.read()

        keep_rules = """
# NewPipeExtractor & Rhino keep rules
-keep class org.schabi.newpipe.** { *; }
-keepclassmembers class org.schabi.newpipe.** { *; }
-keep class org.mozilla.** { *; }
-dontwarn org.mozilla.**
-dontwarn javax.annotation.**
"""
        if "org.schabi.newpipe" not in proguard:
            proguard += keep_rules
            with open(proguard_path, "w", encoding="utf-8") as f:
                f.write(proguard)
            print("Added NewPipeExtractor keep rules to proguard-rules.pro")

    # 6. Update app/build.gradle
    build_gradle = os.path.join(ANDROID_DIR, "app", "build.gradle")
    if os.path.exists(build_gradle):
        with open(build_gradle, "r", encoding="utf-8") as f:
            content = f.read()

        # Remove old heavy youtubedl-android dependencies if present
        content = re.sub(r".*youtubedl-android.*\n?", "", content)

        dep_line = """
    // Lightweight pure-Java YouTube extractor engine (NewPipeExtractor v0.27.1, no Python/FFmpeg bloat)
    coreLibraryDesugaring 'com.android.tools:desugar_jdk_libs_nio:2.1.5'
    implementation('com.github.TeamNewPipe:NewPipeExtractor:v0.27.1') {
        exclude group: 'com.google.code.findbugs', module: 'jsr305'
    }
"""
        if "NewPipeExtractor" not in content and "dependencies {" in content:
            content = content.replace("dependencies {", f"dependencies {{\n{dep_line}")
            print("Added NewPipeExtractor v0.27.1 + desugar_jdk_libs_nio to app/build.gradle")

        # Android Auto: Car App Library (park halinde video ekranı + araç hızı)
        car_deps = """
    implementation 'androidx.car.app:app:1.7.0'
    implementation 'androidx.car.app:app-projected:1.7.0'
"""
        if "androidx.car.app:app:" not in content and "dependencies {" in content:
            content = content.replace("dependencies {", f"dependencies {{\n{car_deps}", 1)
            print("Added androidx.car.app 1.7.0 to app/build.gradle")

        # Enable coreLibraryDesugaringEnabled in android block
        desugar_block = """
    compileOptions {
        sourceCompatibility JavaVersion.VERSION_17
        targetCompatibility JavaVersion.VERSION_17
        coreLibraryDesugaringEnabled true
    }
"""
        if "coreLibraryDesugaringEnabled" not in content and "defaultConfig {" in content:
            content = content.replace("defaultConfig {", f"{desugar_block}\n    defaultConfig {{")
            print("Enabled coreLibraryDesugaring in app/build.gradle")

        # Support both arm64-v8a (phones) and x86_64 (BlueStacks / PC emulators)
        abi_line = """
        ndk {
            abiFilters "arm64-v8a", "x86_64"
        }
"""
        if "abiFilters" in content:
            content = re.sub(r'abiFilters\s+["\'][^"\']*["\'](,\s*["\'][^"\']*["\'])*', 'abiFilters "arm64-v8a", "x86_64"', content)
        elif "defaultConfig {" in content:
            content = content.replace("defaultConfig {", f"defaultConfig {{\n{abi_line}")
            print("Added arm64-v8a and x86_64 abiFilters to build.gradle")

        # Disable minification in release build
        if "minifyEnabled enableMinifyInReleaseBuilds" in content:
            content = content.replace("minifyEnabled enableMinifyInReleaseBuilds", "minifyEnabled false")
        if "shrinkResources enableShrinkResources.toBoolean()" in content:
            content = content.replace("shrinkResources enableShrinkResources.toBoolean()", "shrinkResources false")

        # Enable release signing using debug keystore
        if "signingConfig signingConfigs.release" in content:
            content = content.replace("signingConfig signingConfigs.release", "signingConfig signingConfigs.debug")
        elif "signingConfig signingConfigs.debug" not in content:
            content = content.replace("buildTypes {", "buildTypes {\n        release {\n            signingConfig signingConfigs.debug\n        }")

        with open(build_gradle, "w", encoding="utf-8") as f:
            f.write(content)
        print("Updated app/build.gradle")

    # 7. Register YoutubeDLPackage in MainApplication.kt
    main_app_path = os.path.join(ANDROID_DIR, "app", "src", "main", "java", "com", "erenakgul02", "mobilmediatoolkit", "MainApplication.kt")
    if os.path.exists(main_app_path):
        with open(main_app_path, "r", encoding="utf-8") as f:
            app_code = f.read()

        # Clean up any old youtubedl-android imports/calls if re-run
        app_code = re.sub(r"import com\.yausername\..*\n?", "", app_code)

        pkg_import = "import com.erenakgul02.mobilmediatoolkit.nativemodules.YoutubeDLPackage"
        if pkg_import not in app_code:
            lines = app_code.splitlines()
            new_lines = []
            for line in lines:
                new_lines.append(line)
                if line.startswith("package "):
                    new_lines.append(pkg_import)
            app_code = "\n".join(new_lines)

        if "YoutubeDLPackage()" not in app_code:
            if "PackageList(this).packages.apply {" in app_code:
                app_code = app_code.replace(
                    "PackageList(this).packages.apply {",
                    "PackageList(this).packages.apply {\n            add(YoutubeDLPackage())"
                )
            elif "PackageList(this).packages" in app_code:
                app_code = app_code.replace(
                    "PackageList(this).packages",
                    "PackageList(this).packages.apply { add(YoutubeDLPackage()) }"
                )
            print("Registered YoutubeDLPackage in MainApplication.kt")

        with open(main_app_path, "w", encoding="utf-8") as f:
            f.write(app_code)

    print("Native setup (NewPipeExtractor v0.27.1) completed successfully!")

if __name__ == "__main__":
    setup_native()
