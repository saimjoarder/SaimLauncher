package net.kdt.pojavlaunch;

import static net.kdt.pojavlaunch.Architecture.archAsString;

import android.app.Activity;
import android.content.res.AssetManager;
import android.util.Log;

import com.kdt.mcgui.ProgressLayout;

import net.kdt.pojavlaunch.multirt.MultiRTUtils;
import net.kdt.pojavlaunch.multirt.Runtime;
import net.kdt.pojavlaunch.progresskeeper.DownloaderProgressWrapper;
import net.kdt.pojavlaunch.utils.DownloadUtils;
import net.kdt.pojavlaunch.utils.SignatureCheckUtil;
import net.kdt.pojavlaunch.value.launcherprofiles.LauncherProfiles;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.Map;

/** Installs and updates the internal Java 17, 21 and 25 runtimes. */
public class JRE17Util {
    /* Runtime files hosted by the MojoLauncher project, verified against assets/cert.pem */
    private static final String DOWNLOAD_URL = "https://mojolauncher.github.io/jre-download/";
    private static final long UPDATE_CHECK_INTERVAL_MS = 3L * 24 * 60 * 60 * 1000;

    /* Keep in ascending Java version order */
    private enum InternalRuntime {
        JRE_17(17, "Internal-17", "components/jre-new"),
        JRE_21(21, "Internal-21", "components/jre-21"),
        JRE_25(25, "Internal-25", "components/jre-25");

        final int javaVersion;
        final String name;
        final String path;

        InternalRuntime(int javaVersion, String name, String path) {
            this.javaVersion = javaVersion;
            this.name = name;
            this.path = path;
        }
    }

    private static InternalRuntime findByName(String name) {
        for (InternalRuntime internal : InternalRuntime.values()) {
            if (internal.name.equals(name)) return internal;
        }
        return null;
    }

    private static InternalRuntime findNearest(int javaVersion) {
        for (InternalRuntime internal : InternalRuntime.values()) {
            if (internal.javaVersion >= javaVersion) return internal;
        }
        return null;
    }

    /** @return true if everything is good, false otherwise.  */
    public static boolean installNewJreIfNeeded(Activity activity, JMinecraftVersionList.Version versionInfo) {
        if (versionInfo.javaVersion == null || "jre-legacy".equalsIgnoreCase(versionInfo.javaVersion.component))
            return true;

        int required = versionInfo.javaVersion.majorVersion;
        LauncherProfiles.load();
        String selectedName = Tools.getSelectedRuntime(LauncherProfiles.getCurrentProfile());
        Runtime selected = MultiRTUtils.read(selectedName);

        InternalRuntime target;
        if (selected.javaVersion >= required) {
            // Keep the user's choice, only keep it up to date if it is one of ours
            target = findByName(selected.name);
            if (target == null) return true;
        } else {
            target = findNearest(required);
            String installedName = MultiRTUtils.getNearestJreName(required);
            if (installedName != null) {
                Runtime installed = MultiRTUtils.read(installedName);
                if (target == null || installed.javaVersion <= target.javaVersion) {
                    target = findByName(installed.name);
                    // An imported runtime is already the closest match
                    if (target == null) return true;
                }
            }
        }

        // Tools.pickRuntime() chooses the nearest installed runtime at launch time
        if (target != null && ensureInstalled(activity.getAssets(), target)) return true;
        showRuntimeFail(activity, versionInfo);
        return false;
    }

    private static boolean ensureInstalled(AssetManager assets, InternalRuntime runtime) {
        String installedVersion = MultiRTUtils.__internal__readBinpackVersion(runtime.name);

        // A Java 17 bundled in the APK takes priority, as before
        if (runtime == InternalRuntime.JRE_17) {
            String bundledVersion = readBundledVersion(assets, runtime);
            if (bundledVersion != null) {
                return bundledVersion.equals(installedVersion) || unpackBundled(assets, runtime, bundledVersion);
            }
        }

        File versionFile = new File(Tools.MULTIRT_HOME, runtime.name + "/pojav_version");
        if (installedVersion != null
                && System.currentTimeMillis() - versionFile.lastModified() < UPDATE_CHECK_INTERVAL_MS) {
            return true;
        }

        String remoteVersion;
        try {
            remoteVersion = DownloadUtils.downloadString(DOWNLOAD_URL + runtime.path + "/version");
        } catch (IOException e) {
            Log.w("JREInstall", "Failed to check " + runtime.name, e);
            return installedVersion != null; // offline: use what we have
        }

        if (remoteVersion.equals(installedVersion)) {
            //noinspection ResultOfMethodCallIgnored
            versionFile.setLastModified(System.currentTimeMillis());
            return true;
        }
        return downloadAndInstall(assets, runtime, remoteVersion, installedVersion != null);
    }

    private static String readBundledVersion(AssetManager assets, InternalRuntime runtime) {
        try {
            return Tools.read(assets.open(runtime.path + "/version"));
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean unpackBundled(AssetManager assets, InternalRuntime runtime, String version) {
        try {
            MultiRTUtils.installRuntimeNamedBinpack(
                    assets.open(runtime.path + "/universal.tar.xz"),
                    assets.open(runtime.path + "/bin-" + archAsString(Tools.DEVICE_ARCHITECTURE) + ".tar.xz"),
                    runtime.name, version);
            MultiRTUtils.postPrepare(runtime.name);
            MultiRTUtils.forceReread(runtime.name);
            return true;
        } catch (IOException e) {
            Log.e("JREInstall", "Bundled runtime unpack failed", e);
            return false;
        }
    }

    /**
     * @param versionSignatures the remote "version" file: one "file:signature" line per archive
     * @param hasOldInstall whether an older copy exists to fall back on if the download fails
     */
    private static boolean downloadAndInstall(AssetManager assets, InternalRuntime runtime,
                                              String versionSignatures, boolean hasOldInstall) {
        String universalName = "universal.tar.xz";
        String platformName = "bin-" + archAsString(Tools.DEVICE_ARCHITECTURE) + ".tar.xz";
        Map<String, byte[]> signatures = SignatureCheckUtil.decodeSignatureBundle(versionSignatures);
        if (!signatures.containsKey(universalName) || !signatures.containsKey(platformName)) {
            Log.e("JREInstall", runtime.name + " is not available for this device");
            return hasOldInstall;
        }

        File universal = null, platform = null;
        try {
            SignatureCheckUtil checker = SignatureCheckUtil.create(assets);
            universal = File.createTempFile("jre-", "-universal", Tools.DIR_CACHE);
            platform = File.createTempFile("jre-", "-platform", Tools.DIR_CACHE);
            try {
                download(runtime, universalName, universal, checker, signatures);
                download(runtime, platformName, platform, checker, signatures);
            } catch (IOException e) {
                Log.e("JREInstall", "Runtime download failed", e);
                // With an older copy to use, wait for the next update interval before retrying
                if (hasOldInstall) //noinspection ResultOfMethodCallIgnored
                    new File(Tools.MULTIRT_HOME, runtime.name + "/pojav_version")
                            .setLastModified(System.currentTimeMillis());
                return hasOldInstall;
            }

            try (FileInputStream universalStream = new FileInputStream(universal);
                 FileInputStream platformStream = new FileInputStream(platform)) {
                MultiRTUtils.installRuntimeNamedBinpack(universalStream, platformStream,
                        runtime.name, versionSignatures);
                MultiRTUtils.postPrepare(runtime.name);
                MultiRTUtils.forceReread(runtime.name);
                return true;
            } catch (IOException e) {
                Log.e("JREInstall", "Runtime install failed", e);
                // Do not leave a half unpacked runtime behind
                MultiRTUtils.removeRuntimeNamed(runtime.name);
                return false;
            }
        } catch (IOException e) {
            Log.e("JREInstall", "Runtime install failed", e);
            return false;
        } finally {
            ProgressLayout.clearProgress(ProgressLayout.UNPACK_RUNTIME);
            if (universal != null) //noinspection ResultOfMethodCallIgnored
                universal.delete();
            if (platform != null) //noinspection ResultOfMethodCallIgnored
                platform.delete();
        }
    }

    private static void download(InternalRuntime runtime, String fileName, File output,
                                 SignatureCheckUtil checker, Map<String, byte[]> signatures) throws IOException {
        DownloaderProgressWrapper progress = new DownloaderProgressWrapper(
                R.string.mcl_launch_downloading_progress, ProgressLayout.UNPACK_RUNTIME);
        progress.extraString = "Java " + runtime.javaVersion;
        DownloadUtils.downloadFileMonitored(DOWNLOAD_URL + runtime.path + "/" + fileName,
                output, new byte[8192], progress);
        try (FileInputStream stream = new FileInputStream(output)) {
            if (!checker.verify(stream, signatures.get(fileName)))
                throw new IOException("Signature check failed for " + fileName);
        }
    }

    private static void showRuntimeFail(Activity activity, JMinecraftVersionList.Version verInfo) {
        Tools.dialogOnUiThread(activity, activity.getString(R.string.global_error),
                activity.getString(R.string.multirt_nocompartiblert, verInfo.javaVersion.majorVersion));
    }
}
