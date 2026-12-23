package org.pocketdroid.converter;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Minimal GitHub REST client used by the converter. It deliberately contains no
 * logging so tokens and signed URLs are never written to logcat or shown in the UI.
 */
final class GitHubClient {
    private static final String API = "https://api.github.com";
    private static final String UPLOADS = "https://uploads.github.com";
    private static final String API_VERSION = "2022-11-28";
    private static final String ACCEPT_JSON = "application/vnd.github+json";
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 120000;

    static final class ApiException extends Exception {
        final int status;

        ApiException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private final String token;

    GitHubClient(String token) {
        this.token = token;
    }

    JSONObject getUser() throws IOException, ApiException {
        return parseObject(request("GET", API + "/user", null, ACCEPT_JSON, 4));
    }

    JSONObject getRepo(String owner, String repo) throws IOException, ApiException {
        return parseObject(request("GET", repoUrl(owner, repo), null, ACCEPT_JSON, 4));
    }

    long createDraftRelease(String owner, String repo, String branch, String tag, String title, String body)
            throws IOException, ApiException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("tag_name", tag);
            payload.put("target_commitish", branch);
            payload.put("name", title);
            payload.put("body", body);
            payload.put("draft", true);
            payload.put("prerelease", false);
        } catch (Exception e) {
            throw new IOException("Could not build release request.", e);
        }
        try {
            JSONObject created = parseObject(request("POST", repoUrl(owner, repo) + "/releases", payload, ACCEPT_JSON, 1));
            try {
                return created.getLong("id");
            } catch (Exception e) {
                throw new IOException("Release response did not contain an id.", e);
            }
        } catch (IOException e) {
            // A timeout can occur after GitHub created the draft. Check by unique tag before giving up.
            try {
                Long existing = findReleaseByTag(owner, repo, tag);
                if (existing != null) {
                    return existing;
                }
            } catch (Exception ignored) {
                // Fall through to the original error.
            }
            throw e;
        }
    }

    private Long findReleaseByTag(String owner, String repo, String tag) throws IOException, ApiException {
        JSONArray releases = parseArray(request("GET", repoUrl(owner, repo) + "/releases?per_page=100", null, ACCEPT_JSON, 3));
        for (int i = 0; i < releases.length(); i++) {
            JSONObject release = releases.optJSONObject(i);
            if (release != null && tag.equals(release.optString("tag_name"))) {
                return release.optLong("id");
            }
        }
        return null;
    }

    long uploadAsset(String owner, String repo, long releaseId, String assetName, File file)
            throws IOException, ApiException {
        IOException lastIo = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return uploadAssetOnce(owner, repo, releaseId, assetName, file);
            } catch (ApiException e) {
                if ((e.status >= 500 || e.status == 429) && attempt < 2) {
                    sleepQuietly(1500L * (attempt + 1));
                    continue;
                }
                throw e;
            } catch (IOException e) {
                lastIo = e;
                // The upload may have completed before the connection dropped.
                try {
                    Long existingId = findAssetId(owner, repo, releaseId, assetName);
                    if (existingId != null) {
                        return existingId;
                    }
                } catch (Exception ignored) {
                    // Retry below.
                }
                if (attempt < 2) {
                    sleepQuietly(1500L * (attempt + 1));
                    continue;
                }
                throw e;
            }
        }
        throw lastIo != null ? lastIo : new IOException("Asset upload failed.");
    }

    private long uploadAssetOnce(String owner, String repo, long releaseId, String assetName, File file)
            throws IOException, ApiException {
        String url = UPLOADS + "/repos/" + enc(owner) + "/" + enc(repo) + "/releases/" + releaseId
                + "/assets?name=" + enc(assetName);
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setRequestProperty("User-Agent", "PocketDroid-Converter");
        connection.setRequestProperty("Accept", ACCEPT_JSON);
        connection.setRequestProperty("X-GitHub-Api-Version", API_VERSION);
        connection.setRequestProperty("Authorization", "Bearer " + token);
        connection.setRequestProperty("Content-Type", "application/octet-stream");
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(file.length());
        try {
            try (InputStream in = new BufferedInputStream(new FileInputStream(file));
                 OutputStream out = new BufferedOutputStream(connection.getOutputStream())) {
                copy(in, out);
            }
            int code = connection.getResponseCode();
            String responseBody = readStream(code >= 400 ? connection.getErrorStream() : connection.getInputStream());
            if (code == 201) {
                return new JSONObject(responseBody).getLong("id");
            }
            throw new ApiException(code, extractMessage(code, responseBody));
        } catch (ApiException e) {
            throw e;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Invalid response while uploading " + assetName + ".", e);
        } finally {
            connection.disconnect();
        }
    }

    private Long findAssetId(String owner, String repo, long releaseId, String assetName)
            throws IOException, ApiException {
        String raw = request("GET", repoUrl(owner, repo) + "/releases/" + releaseId + "/assets?per_page=100",
                null, ACCEPT_JSON, 2);
        try {
            JSONArray assets = new JSONArray(raw);
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset != null && assetName.equals(asset.optString("name"))) {
                    return asset.optLong("id");
                }
            }
        } catch (Exception e) {
            throw new IOException("Invalid assets response.", e);
        }
        return null;
    }

    void dispatchWorkflow(String owner, String repo, String workflowFile, String branch, JSONObject inputs)
            throws IOException, ApiException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("ref", branch);
            payload.put("inputs", inputs);
        } catch (Exception e) {
            throw new IOException("Could not build dispatch request.", e);
        }
        request("POST", repoUrl(owner, repo) + "/actions/workflows/" + enc(workflowFile) + "/dispatches",
                payload, ACCEPT_JSON, 1);
    }

    JSONArray listWorkflowRuns(String owner, String repo, String workflowFile, int perPage)
            throws IOException, ApiException {
        String raw = request("GET",
                repoUrl(owner, repo) + "/actions/workflows/" + enc(workflowFile) + "/runs?per_page=" + perPage,
                null, ACCEPT_JSON, 4);
        try {
            return new JSONObject(raw).optJSONArray("workflow_runs");
        } catch (Exception e) {
            throw new IOException("Invalid workflow runs response.", e);
        }
    }

    JSONObject getRun(String owner, String repo, long runId) throws IOException, ApiException {
        return parseObject(request("GET", repoUrl(owner, repo) + "/actions/runs/" + runId, null, ACCEPT_JSON, 4));
    }

    JSONArray listRunJobs(String owner, String repo, long runId) throws IOException, ApiException {
        String raw = request("GET", repoUrl(owner, repo) + "/actions/runs/" + runId + "/jobs?per_page=20", null, ACCEPT_JSON, 3);
        return parseObject(raw).optJSONArray("jobs");
    }

    JSONArray listRunArtifacts(String owner, String repo, long runId) throws IOException, ApiException {
        String raw = request("GET", repoUrl(owner, repo) + "/actions/runs/" + runId + "/artifacts?per_page=100",
                null, ACCEPT_JSON, 4);
        return parseObject(raw).optJSONArray("artifacts");
    }

    void downloadRunLogs(String owner, String repo, long runId, File destination) throws IOException, ApiException {
        download(repoUrl(owner, repo) + "/actions/runs/" + runId + "/logs", ACCEPT_JSON, destination, 3);
    }

    void downloadArtifact(String owner, String repo, long artifactId, File destination) throws IOException, ApiException {
        download(repoUrl(owner, repo) + "/actions/artifacts/" + artifactId + "/zip", ACCEPT_JSON, destination, 3);
    }

    void deleteRelease(String owner, String repo, long releaseId) throws IOException, ApiException {
        try {
            request("DELETE", repoUrl(owner, repo) + "/releases/" + releaseId, null, ACCEPT_JSON, 3);
        } catch (ApiException e) {
            if (e.status != 404) {
                throw e;
            }
        }
    }

    private String request(String method, String url, JSONObject body, String accept, int attempts)
            throws IOException, ApiException {
        IOException lastIo = null;
        ApiException lastApi = null;
        for (int attempt = 0; attempt < attempts; attempt++) {
            try {
                return requestOnce(method, url, body, accept);
            } catch (ApiException e) {
                lastApi = e;
                if ((e.status >= 500 || e.status == 429) && attempt < attempts - 1) {
                    sleepQuietly(1500L * (attempt + 1));
                    continue;
                }
                throw e;
            } catch (IOException e) {
                lastIo = e;
                if (attempt < attempts - 1) {
                    sleepQuietly(1500L * (attempt + 1));
                    continue;
                }
                throw e;
            }
        }
        if (lastApi != null) {
            throw lastApi;
        }
        throw lastIo != null ? lastIo : new IOException("Request failed.");
    }

    private String requestOnce(String method, String url, JSONObject body, String accept)
            throws IOException, ApiException {
        String currentUrl = url;
        for (int redirect = 0; redirect < 5; redirect++) {
            HttpURLConnection connection = (HttpURLConnection) new URL(currentUrl).openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod(method);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("User-Agent", "PocketDroid-Converter");
            connection.setRequestProperty("Accept", accept);
            if (isGitHubApiUrl(currentUrl)) {
                connection.setRequestProperty("Authorization", "Bearer " + token);
                connection.setRequestProperty("X-GitHub-Api-Version", API_VERSION);
            }
            try {
                if (body != null && !"GET".equals(method) && !"DELETE".equals(method)) {
                    byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                    connection.setDoOutput(true);
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    connection.setFixedLengthStreamingMode(bytes.length);
                    try (OutputStream out = connection.getOutputStream()) {
                        out.write(bytes);
                    }
                }
                int code = connection.getResponseCode();
                if ((code == 301 || code == 302 || code == 303 || code == 307 || code == 308)
                        && "GET".equals(method)) {
                    String location = connection.getHeaderField("Location");
                    if (location == null) {
                        throw new IOException("Redirect without Location header.");
                    }
                    currentUrl = new URL(new URL(currentUrl), location).toString();
                    continue;
                }
                String responseBody = readStream(code >= 400 ? connection.getErrorStream() : connection.getInputStream());
                if (code >= 200 && code < 300) {
                    return responseBody;
                }
                throw new ApiException(code, extractMessage(code, responseBody));
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Too many redirects.");
    }

    private void download(String url, String accept, File destination, int attempts)
            throws IOException, ApiException {
        IOException lastIo = null;
        ApiException lastApi = null;
        for (int attempt = 0; attempt < attempts; attempt++) {
            try {
                downloadOnce(url, accept, destination);
                return;
            } catch (ApiException e) {
                lastApi = e;
                if ((e.status >= 500 || e.status == 429) && attempt < attempts - 1) {
                    sleepQuietly(1500L * (attempt + 1));
                    continue;
                }
                throw e;
            } catch (IOException e) {
                lastIo = e;
                if (attempt < attempts - 1) {
                    sleepQuietly(1500L * (attempt + 1));
                    continue;
                }
                throw e;
            }
        }
        if (lastApi != null) {
            throw lastApi;
        }
        throw lastIo != null ? lastIo : new IOException("Download failed.");
    }

    private void downloadOnce(String url, String accept, File destination)
            throws IOException, ApiException {
        String currentUrl = url;
        for (int redirect = 0; redirect < 8; redirect++) {
            HttpURLConnection connection = (HttpURLConnection) new URL(currentUrl).openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("User-Agent", "PocketDroid-Converter");
            connection.setRequestProperty("Accept", accept);
            if (isGitHubApiUrl(currentUrl)) {
                connection.setRequestProperty("Authorization", "Bearer " + token);
                connection.setRequestProperty("X-GitHub-Api-Version", API_VERSION);
            }
            try {
                int code = connection.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null) {
                        throw new IOException("Redirect without Location header.");
                    }
                    currentUrl = new URL(new URL(currentUrl), location).toString();
                    continue;
                }
                if (code != 200) {
                    String errorBody = readStream(connection.getErrorStream());
                    throw new ApiException(code, extractMessage(code, errorBody));
                }
                File parent = destination.getParentFile();
                if (parent != null) {
                    parent.mkdirs();
                }
                try (InputStream in = new BufferedInputStream(connection.getInputStream());
                     OutputStream out = new BufferedOutputStream(new FileOutputStream(destination))) {
                    copy(in, out);
                }
                return;
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Too many redirects while downloading.");
    }

    private static JSONObject parseObject(String raw) throws IOException {
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            throw new IOException("Invalid JSON object in GitHub response.", e);
        }
    }

    private static JSONArray parseArray(String raw) throws IOException {
        try {
            return new JSONArray(raw);
        } catch (Exception e) {
            throw new IOException("Invalid JSON array in GitHub response.", e);
        }
    }

    private static boolean isGitHubApiUrl(String url) {
        return url.startsWith("https://api.github.com/") || url.startsWith("https://uploads.github.com/");
    }

    private static String repoUrl(String owner, String repo) {
        return API + "/repos/" + enc(owner) + "/" + enc(repo);
    }

    private static String enc(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return value;
        }
    }

    private static String readStream(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        try (InputStream input = in; ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
            copy(input, buffer);
            return buffer.toString("UTF-8");
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        out.flush();
    }

    private static String extractMessage(int code, String body) {
        String message = "";
        if (body != null && !body.isEmpty()) {
            try {
                JSONObject json = new JSONObject(body);
                message = json.optString("message", "");
                String details = json.optString("documentation_url", "");
                if (!details.isEmpty()) {
                    message = message.isEmpty() ? details : message + " (" + details + ")";
                }
            } catch (Exception ignored) {
                message = body.length() > 300 ? body.substring(0, 300) + "..." : body;
            }
        }
        if (message == null || message.trim().isEmpty()) {
            message = "GitHub API request failed.";
        }
        return "HTTP " + code + ": " + message.trim();
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
