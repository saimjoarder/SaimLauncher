package net.kdt.pojavlaunch.utils;

import android.content.res.AssetManager;

import androidx.annotation.Keep;

import com.kdt.mcgui.ProgressLayout;

import net.kdt.pojavlaunch.Architecture;
import net.kdt.pojavlaunch.JMinecraftVersionList;
import net.kdt.pojavlaunch.R;
import net.kdt.pojavlaunch.Tools;
import net.kdt.pojavlaunch.progresskeeper.DownloaderProgressWrapper;
import net.kdt.pojavlaunch.value.DependentLibrary;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Supplies Android builds of LWJGL 3.3.2+ (1.20.2 and newer), matching the version the game asks for.
 * Only the GLFW classes are still taken from our own lwjgl-glfw-classes.jar, so input is unchanged.
 * The substitution list and the builds it points to come from MojoLauncher.
 */
public class LwjglSupport {
    /* Classes written by this project, which must override the ones in the downloaded GLFW jar */
    private static final Pattern OWN_CLASSES = Pattern.compile(
            "android/util/.*|org/lwjgl/glfw/(GLFW|CallbackBridge|Callbacks|GLFWWindowProperties|GLFWNative[A-Za-z0-9]+)(\\$.*)?\\.class");

    @Keep
    private static class Substitutions {
        Map<String, Library> libraries;
        Map<String, String> artifactMapping;
    }
    @Keep
    private static class Library {
        boolean skip;
        Map<String, String> natives;
        Downloads downloads;
    }
    @Keep
    private static class Downloads {
        Artifact artifact;
        Map<String, Artifact> classifiers;
    }
    @Keep
    private static class Artifact {
        String path, sha1, url;
    }

    public static class Setup {
        public final String classPath;
        public final String nativesPath;

        Setup(String classPath, String nativesPath) {
            this.classPath = classPath;
            this.nativesPath = nativesPath;
        }
    }

    private static String findVersion(JMinecraftVersionList.Version info) {
        for (DependentLibrary library : info.libraries) {
            String[] parts = library.name.split(":");
            if (parts.length == 3 && parts[0].equals("org.lwjgl") && parts[1].equals("lwjgl")) return parts[2];
        }
        return null;
    }

    /** @return true if the version needs a newer LWJGL than the bundled 3.3.1 */
    public static boolean isNeeded(JMinecraftVersionList.Version info) {
        String version = findVersion(info);
        if (version == null) return false;
        String[] numbers = version.split("[.-]");
        if (numbers.length < 3) return false;
        int value = Integer.parseInt(numbers[0]) * 10000
                + Integer.parseInt(numbers[1]) * 100 + Integer.parseInt(numbers[2]);
        return value >= 30302;
    }

    /** Downloads whatever is missing, unpacks the natives and builds the LWJGL classpath. */
    public static Setup install(AssetManager assets, JMinecraftVersionList.Version info) throws IOException {
        Substitutions substitutions = Tools.GLOBAL_GSON.fromJson(
                Tools.read(assets.open("substitutions.json")), Substitutions.class);
        Map<String, Artifact> jars = new LinkedHashMap<>();
        Map<String, Artifact> natives = new LinkedHashMap<>();
        String architecture = architectureKey();

        for (DependentLibrary item : info.libraries) {
            if (!item.name.startsWith("org.lwjgl:")) continue;
            String name = substitutions.artifactMapping.get(item.name);
            if (name == null) name = item.name;
            Library library = substitutions.libraries.get(name);
            if (library == null) {
                if (name.split(":").length > 3) continue; // desktop natives
                throw new IOException("No Android build of " + name);
            }
            if (library.skip) continue;
            jars.put(library.downloads.artifact.path, library.downloads.artifact);
            if (library.natives != null) {
                String classifier = library.natives.get(architecture);
                Artifact nativeJar = classifier == null ? null : library.downloads.classifiers.get(classifier);
                if (nativeJar == null) throw new IOException("No " + architecture + " natives for " + name);
                natives.put(nativeJar.path, nativeJar);
            }
        }

        // Kept apart from the libraries folder, which may hold Mojang's jars under the same names
        File root = new File(Tools.DIR_GAME_HOME, "lwjgl-android");
        // Natives must be in internal storage, or Android refuses to load them
        File nativesDir = new File(Tools.DIR_DATA, "lwjgl-natives/" + findVersion(info));
        if (!nativesDir.isDirectory() && !nativesDir.mkdirs()) throw new IOException("Can't create " + nativesDir);

        File overlay = new File(nativesDir, "glfw-overlay.jar");
        writeOverlay(overlay);
        StringBuilder classPath = new StringBuilder(overlay.getAbsolutePath());
        for (Artifact artifact : jars.values()) {
            classPath.append(':').append(fetch(root, artifact).getAbsolutePath());
        }
        for (Artifact artifact : natives.values()) unpackNatives(fetch(root, artifact), nativesDir);
        return new Setup(classPath.toString(), nativesDir.getAbsolutePath());
    }

    private static String architectureKey() throws IOException {
        switch (Tools.DEVICE_ARCHITECTURE) {
            case Architecture.ARCH_ARM: return "android-arm";
            case Architecture.ARCH_ARM64: return "android-arm64";
            case Architecture.ARCH_X86: return "android-x86";
            case Architecture.ARCH_X86_64: return "android-x86_64";
            default: throw new IOException("Unknown CPU architecture");
        }
    }

    private static File fetch(File root, Artifact artifact) throws IOException {
        File file = new File(root, artifact.path);
        if (file.isFile() && Tools.compareSHA1(file, artifact.sha1)) return file;
        File parent = file.getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("Can't create " + parent);

        File temp = new File(file.getPath() + ".part");
        DownloaderProgressWrapper progress = new DownloaderProgressWrapper(
                R.string.mcl_launch_downloading_progress, ProgressLayout.DOWNLOAD_MINECRAFT);
        progress.extraString = file.getName();
        DownloadUtils.downloadFileMonitored(artifact.url, temp, new byte[8192], progress);
        if (!Tools.compareSHA1(temp, artifact.sha1) || !temp.renameTo(file)) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            throw new IOException("Download failed: " + file.getName());
        }
        return file;
    }

    private static void unpackNatives(File jar, File destination) throws IOException {
        try (ZipFile zip = new ZipFile(jar)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory() || !entry.getName().endsWith(".so")) continue;
                File output = new File(destination, new File(entry.getName()).getName());
                if (output.length() == entry.getSize()) continue;
                try (InputStream in = zip.getInputStream(entry);
                     OutputStream out = new FileOutputStream(output)) {
                    copy(in, out);
                }
            }
        }
    }

    private static void writeOverlay(File output) throws IOException {
        File source = new File(Tools.DIR_GAME_HOME, "lwjgl3/lwjgl-glfw-classes.jar");
        try (ZipFile zip = new ZipFile(source);
             ZipOutputStream out = new ZipOutputStream(new FileOutputStream(output))) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory() || !OWN_CLASSES.matcher(entry.getName()).matches()) continue;
                out.putNextEntry(new ZipEntry(entry.getName()));
                try (InputStream in = zip.getInputStream(entry)) {
                    copy(in, out);
                }
                out.closeEntry();
            }
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
    }
}
