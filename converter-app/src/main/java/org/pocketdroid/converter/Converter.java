package org.pocketdroid.converter;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Runs one draft-release -> GitHub Actions -> artifact conversion. */
final class Converter {
    static final String WORKFLOW_FILE = "convert.yml";

    interface Listener {
        void onEvent(JSONObject event);
    }

    static final class Config {
        String owner;
        String repo;
        String branch;
        String appName;
        String packageName;
        String versionCode;
        String versionName;
        String format;
        File projectFile;
        File iconFile;
    }

    static final class Result {
        final File file;
        final String format;
        final String sha256;
        final String runUrl;
        final File workDir;

        Result(File file, String format, String sha256, String runUrl, File workDir) {
            this.file = file;
            this.format = format;
            this.sha256 = sha256;
            this.runUrl = runUrl;
            this.workDir = workDir;
        }
    }

    static final class ConversionException extends Exception {
        ConversionException(String message) {
            super(message);
        }
    }

    static final class WorkflowFailureException extends Exception {
        final String details;
        final String runUrl;

        WorkflowFailureException(String message, String details, String runUrl) {
            super(message);
            this.details = details;
            this.runUrl = runUrl;
        }
    }

    private Converter() {
    }

    static Result run(Config cfg, String token, File cacheDir, Listener listener) throws Exception {
        validateConfig(cfg);
        validateIcon(cfg.iconFile);

        File workDir = new File(cacheDir, "convert-" + System.currentTimeMillis());
        if (!workDir.mkdirs()) {
            throw new IOException("Could not create a working directory.");
        }

        GitHubClient gh = new GitHubClient(token);
        emitProgress(listener, "Validating GitHub token and repository...", 4);
        JSONObject user = gh.getUser();
        JSONObject repoInfo = gh.getRepo(cfg.owner, cfg.repo);
        JSONObject permissions = repoInfo.optJSONObject("permissions");
        if (permissions != null && !permissions.optBoolean("push", false)) {
            throw new ConversionException("The token does not have write access to " + cfg.owner + "/" + cfg.repo
                    + ". Give the fine-grained token Contents: Read and write and Actions: Read and write access.");
        }
        emitLog(listener, "Authenticated as @" + user.optString("login", "unknown") + " for " + cfg.owner + "/" + cfg.repo + ".");

        String tag = "pocketdroid-" + System.currentTimeMillis();
        emitProgress(listener, "Creating draft release...", 10);
        long releaseId = gh.createDraftRelease(cfg.owner, cfg.repo, cfg.branch, tag,
                "PocketDroid build " + cfg.versionName,
                "Temporary draft created by the PocketDroid converter. It is deleted automatically after the build.");
        emitLog(listener, "Created draft release #" + releaseId + " (tag " + tag + ").");

        boolean dispatched = false;
        boolean runCompleted = false;
        try {
            emitProgress(listener, "Uploading .catrobat project...", 16);
            gh.uploadAsset(cfg.owner, cfg.repo, releaseId, "project.catrobat", cfg.projectFile);

            if (cfg.iconFile != null) {
                emitProgress(listener, "Uploading app icon...", 22);
                gh.uploadAsset(cfg.owner, cfg.repo, releaseId, "icon.png", cfg.iconFile);
            } else {
                emitLog(listener, "No custom icon selected; Catroid will use the project screenshot.");
            }

            emitProgress(listener, "Starting GitHub Actions workflow...", 28);
            Set<Long> knownRunIds = new HashSet<>();
            JSONArray existingRuns = gh.listWorkflowRuns(cfg.owner, cfg.repo, WORKFLOW_FILE, 50);
            if (existingRuns != null) {
                for (int i = 0; i < existingRuns.length(); i++) {
                    JSONObject run = existingRuns.optJSONObject(i);
                    if (run != null) {
                        knownRunIds.add(run.optLong("id"));
                    }
                }
            }

            JSONObject inputs = new JSONObject();
            inputs.put("app_name", cfg.appName);
            inputs.put("package_name", cfg.packageName);
            inputs.put("version_code", cfg.versionCode);
            inputs.put("version_name", cfg.versionName);
            inputs.put("format", cfg.format);
            inputs.put("release_id", String.valueOf(releaseId));
            gh.dispatchWorkflow(cfg.owner, cfg.repo, WORKFLOW_FILE, cfg.branch, inputs);
            dispatched = true;

            emitProgress(listener, "Waiting for workflow run to appear...", 32);
            long runId = waitForNewRun(gh, cfg, knownRunIds, listener);
            String runUrl = "https://github.com/" + cfg.owner + "/" + cfg.repo + "/actions/runs/" + runId;
            emitLog(listener, "Workflow run: " + runUrl);

            JSONObject run = waitForRun(gh, cfg, runId, listener);
            runCompleted = true;
            String conclusion = run.isNull("conclusion") ? "" : run.optString("conclusion", "");
            if (!"success".equals(conclusion)) {
                String details = collectFailureDetails(gh, cfg, runId, workDir, listener);
                throw new WorkflowFailureException("Workflow run failed (" + (conclusion.isEmpty() ? "unknown" : conclusion) + ").",
                        details, runUrl);
            }

            JSONObject artifact = findArtifact(gh, cfg, runId);
            File artifactZip = new File(workDir, "artifact.zip");
            emitProgress(listener, "Downloading result artifact...", 90);
            gh.downloadArtifact(cfg.owner, cfg.repo, artifact.getLong("id"), artifactZip);

            emitProgress(listener, "Unzipping result artifact...", 94);
            File outputDir = new File(workDir, "artifact");
            unzip(artifactZip, outputDir);
            File resultFile = findResultFile(outputDir, "." + cfg.format);
            if (resultFile == null) {
                throw new ConversionException("The downloaded artifact does not contain a ." + cfg.format + " file.");
            }

            emitProgress(listener, "Conversion complete.", 97);
            return new Result(resultFile, cfg.format, sha256(resultFile), runUrl, workDir);
        } finally {
            // If dispatch never happened, or the run already completed, make sure the draft is gone.
            // If the run is still active, workflow cleanup handles deletion so we do not break an in-flight build.
            if (!dispatched || runCompleted) {
                try {
                    gh.deleteRelease(cfg.owner, cfg.repo, releaseId);
                } catch (Exception ignored) {
                    // Workflow cleanup is authoritative; a 404 here means it is already gone.
                }
            }
        }
    }

    private static void validateConfig(Config cfg) throws ConversionException {
        if (cfg.owner == null || !cfg.owner.matches("[A-Za-z0-9_.-]{1,100}")
                || cfg.repo == null || !cfg.repo.matches("[A-Za-z0-9_.-]{1,100}")) {
            throw new ConversionException("Enter a valid repository as owner/repo.");
        }
        if (cfg.branch == null || cfg.branch.length() > 120 || !cfg.branch.matches("[A-Za-z0-9._/-]+")
                || cfg.branch.startsWith("-") || cfg.branch.contains("..")) {
            throw new ConversionException("Enter a valid branch name (for example develop).");
        }
        if (cfg.appName == null || cfg.appName.trim().isEmpty() || cfg.appName.length() > 80
                || cfg.appName.indexOf('\n') >= 0 || cfg.appName.indexOf('\r') >= 0) {
            throw new ConversionException("App name must be 1-80 characters on a single line.");
        }
        if (cfg.packageName == null
                || !cfg.packageName.matches("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")) {
            throw new ConversionException("Package name must be an application ID like com.example.myapp.");
        }
        if (cfg.versionCode == null || !cfg.versionCode.matches("^[1-9][0-9]{0,9}$")) {
            throw new ConversionException("Version code must be a positive integer.");
        }
        try {
            if (Long.parseLong(cfg.versionCode) > 2100000000L) {
                throw new ConversionException("Version code must be at most 2100000000.");
            }
        } catch (NumberFormatException e) {
            throw new ConversionException("Version code must be a positive integer.");
        }
        if (cfg.versionName == null || !cfg.versionName.matches("^[A-Za-z0-9][A-Za-z0-9._+() -]{0,63}$")) {
            throw new ConversionException("Version name must be 1-64 characters using letters, digits, space and . _ + ( ) -.");
        }
        if (!"apk".equals(cfg.format) && !"aab".equals(cfg.format)) {
            throw new ConversionException("Format must be APK or AAB.");
        }
        if (cfg.projectFile == null || !cfg.projectFile.isFile() || cfg.projectFile.length() == 0) {
            throw new ConversionException("Choose a .catrobat project file first.");
        }
        if (cfg.projectFile.length() > 500L * 1024L * 1024L) {
            throw new ConversionException("Project file is larger than 500 MB.");
        }
    }

    private static void validateIcon(File icon) throws ConversionException {
        if (icon == null) {
            return;
        }
        if (!icon.isFile() || icon.length() == 0) {
            throw new ConversionException("The selected icon file is missing.");
        }
        if (icon.length() > 10L * 1024L * 1024L) {
            throw new ConversionException("Icon must be 10 MB or smaller.");
        }
        try (InputStream in = new FileInputStream(icon)) {
            byte[] header = new byte[8];
            int read = 0;
            while (read < header.length) {
                int n = in.read(header, read, header.length - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
            byte[] png = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
            if (read != header.length) {
                throw new ConversionException("The selected icon is not a valid PNG.");
            }
            for (int i = 0; i < png.length; i++) {
                if (header[i] != png[i]) {
                    throw new ConversionException("The selected icon is not a valid PNG.");
                }
            }
        } catch (IOException e) {
            throw new ConversionException("Could not read the selected icon.");
        }
    }

    private static long waitForNewRun(GitHubClient gh, Config cfg, Set<Long> knownRunIds, Listener listener)
            throws Exception {
        long deadline = System.currentTimeMillis() + 90000L;
        while (System.currentTimeMillis() < deadline) {
            JSONArray runs = gh.listWorkflowRuns(cfg.owner, cfg.repo, WORKFLOW_FILE, 50);
            long newest = -1;
            if (runs != null) {
                for (int i = 0; i < runs.length(); i++) {
                    JSONObject run = runs.optJSONObject(i);
                    if (run == null) {
                        continue;
                    }
                    long id = run.optLong("id", 0);
                    String branch = run.optString("head_branch", "");
                    if (id > 0 && !knownRunIds.contains(id)
                            && (branch.isEmpty() || branch.equals(cfg.branch))) {
                        newest = Math.max(newest, id);
                    }
                }
            }
            if (newest > 0) {
                return newest;
            }
            emitProgress(listener, "Waiting for workflow run to appear...", 34);
            Thread.sleep(5000L);
        }
        throw new ConversionException("The workflow was dispatched but no run appeared within 90 seconds. "
                + "Open the repository's Actions tab to check.");
    }

    private static JSONObject waitForRun(GitHubClient gh, Config cfg, long runId, Listener listener)
            throws Exception {
        long startedAt = System.currentTimeMillis();
        long lastJobsFetch = 0;
        JSONArray jobs = null;
        while (true) {
            JSONObject run = gh.getRun(cfg.owner, cfg.repo, runId);
            String status = run.optString("status", "");
            String conclusion = run.isNull("conclusion") ? "" : run.optString("conclusion", "");
            long now = System.currentTimeMillis();
            if (jobs == null || now - lastJobsFetch > 12000 || "completed".equals(status)) {
                try {
                    jobs = gh.listRunJobs(cfg.owner, cfg.repo, runId);
                } catch (Exception ignored) {
                    // Step details are best-effort; keep polling the run itself.
                }
                lastJobsFetch = now;
            }

            String activeStep = null;
            int percent = 42;
            if (jobs != null && jobs.length() > 0) {
                JSONObject job = jobs.optJSONObject(0);
                JSONArray steps = job == null ? null : job.optJSONArray("steps");
                if (steps != null && steps.length() > 0) {
                    int finished = 0;
                    for (int i = 0; i < steps.length(); i++) {
                        JSONObject step = steps.optJSONObject(i);
                        if (step == null) {
                            continue;
                        }
                        String stepStatus = step.optString("status", "");
                        if ("completed".equals(stepStatus)) {
                            finished++;
                        } else if ("in_progress".equals(stepStatus)) {
                            activeStep = step.optString("name", "");
                        }
                    }
                    percent = 42 + (int) Math.floor(45.0 * finished / steps.length());
                }
            }
            if ("completed".equals(status)) {
                emitProgress(listener, "Workflow completed (" + conclusion + ").", 87);
                return run;
            }
            String message = activeStep != null ? activeStep : ("Workflow " + status.replace('_', ' '));
            emitProgress(listener, message + "...", Math.min(86, percent));

            if (System.currentTimeMillis() - startedAt > 90L * 60L * 1000L) {
                throw new ConversionException("Timed out after 90 minutes waiting for the workflow run.");
            }
            Thread.sleep(6000L);
        }
    }

    private static JSONObject findArtifact(GitHubClient gh, Config cfg, long runId)
            throws Exception {
        JSONArray artifacts = gh.listRunArtifacts(cfg.owner, cfg.repo, runId);
        JSONObject chosen = null;
        if (artifacts != null) {
            for (int i = 0; i < artifacts.length(); i++) {
                JSONObject artifact = artifacts.optJSONObject(i);
                if (artifact == null || artifact.optBoolean("expired", false)) {
                    continue;
                }
                String name = artifact.optString("name", "");
                if (name.startsWith("pocketdroid-") && name.endsWith(cfg.format)) {
                    if (chosen == null || artifact.optLong("id") > chosen.optLong("id")) {
                        chosen = artifact;
                    }
                }
            }
        }
        if (chosen == null) {
            throw new ConversionException("No result artifact was found for this run. "
                    + "Artifacts are kept for 1 day.");
        }
        return chosen;
    }

    private static String collectFailureDetails(GitHubClient gh, Config cfg, long runId, File workDir,
                                                Listener listener) {
        StringBuilder errors = new StringBuilder();
        List<String> tail = new ArrayList<>();
        File logsZip = new File(workDir, "logs.zip");
        try {
            emitProgress(listener, "Build failed. Fetching workflow logs...", 97);
            gh.downloadRunLogs(cfg.owner, cfg.repo, runId, logsZip);
            try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(logsZip)))) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (entry.isDirectory()) {
                        continue;
                    }
                    BufferedReader reader = new BufferedReader(new InputStreamReader(zis, StandardCharsets.UTF_8));
                    String line;
                    int lineCount = 0;
                    while ((line = reader.readLine()) != null && lineCount < 25000) {
                        lineCount++;
                        line = stripAnsi(line).trim();
                        if (line.isEmpty()) {
                            continue;
                        }
                        tail.add(line);
                        if (tail.size() > 30) {
                            tail.remove(0);
                        }
                        if ((line.contains("##[error]") || line.contains("FAILURE: Build failed")
                                || line.contains("What went wrong") || line.startsWith("> Task :")
                                && line.contains("FAILED"))
                                && errors.length() < 6000) {
                            errors.append(line.replace("##[error]", "").trim()).append('\n');
                        }
                    }
                }
            }
        } catch (Exception e) {
            return "Could not download workflow logs (" + e.getClass().getSimpleName()
                    + "). Open the run page to read the logs.";
        } finally {
            //noinspection ResultOfMethodCallIgnored
            logsZip.delete();
        }
        if (errors.length() > 0) {
            return truncate(errors.toString().trim(), 6000);
        }
        if (!tail.isEmpty()) {
            StringBuilder fallback = new StringBuilder();
            for (String line : tail) {
                fallback.append(line).append('\n');
            }
            return truncate(fallback.toString().trim(), 6000);
        }
        return "The workflow failed without readable log lines. Open the run page for details.";
    }

    private static String stripAnsi(String text) {
        return text.replaceAll("\\u001B\\[[;\\d]*m", "");
    }

    private static String truncate(String text, int maxChars) {
        return text.length() <= maxChars ? text : text.substring(0, maxChars) + "\n... (truncated)";
    }

    static void unzip(File zipFile, File destination) throws IOException {
        String destPath = destination.getCanonicalPath() + File.separator;
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
            ZipEntry entry;
            byte[] buffer = new byte[64 * 1024];
            while ((entry = zis.getNextEntry()) != null) {
                File outFile = new File(destination, entry.getName());
                String canonical = outFile.getCanonicalPath();
                if (!canonical.startsWith(destPath)) {
                    throw new IOException("Unsafe path in archive: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    //noinspection ResultOfMethodCallIgnored
                    outFile.mkdirs();
                    continue;
                }
                File parent = outFile.getParentFile();
                if (parent != null) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                try (OutputStream out = new FileOutputStream(outFile)) {
                    int read;
                    while ((read = zis.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                    }
                }
            }
        }
    }

    private static File findResultFile(File dir, String extension) {
        File[] children = dir.listFiles();
        if (children == null) {
            return null;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                File found = findResultFile(child, extension);
                if (found != null) {
                    return found;
                }
            } else if (child.getName().endsWith(extension)) {
                return child;
            }
        }
        return null;
    }

    private static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }

    private static void emitProgress(Listener listener, String message, int percent) {
        if (listener == null) {
            return;
        }
        try {
            JSONObject event = new JSONObject();
            event.put("type", "progress");
            event.put("message", message);
            event.put("percent", percent);
            listener.onEvent(event);
        } catch (Exception ignored) {
            // UI event is best-effort.
        }
    }

    private static void emitLog(Listener listener, String message) {
        if (listener == null) {
            return;
        }
        try {
            JSONObject event = new JSONObject();
            event.put("type", "log");
            event.put("message", message);
            listener.onEvent(event);
        } catch (Exception ignored) {
            // UI event is best-effort.
        }
    }
}
