package sk.fourq.otaupdate;

import android.Manifest;
import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.util.Log;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import io.flutter.embedding.engine.plugins.FlutterPlugin;
import io.flutter.embedding.engine.plugins.activity.ActivityAware;
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding;
import io.flutter.plugin.common.BinaryMessenger;
import io.flutter.plugin.common.EventChannel;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;
import io.flutter.plugin.common.PluginRegistry;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import okio.BufferedSink;
import okio.Okio;

import org.jetbrains.annotations.NotNull;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;

/**
 * OtaUpdatePlugin - SAFE & ROBUST VERSION
 */
@TargetApi(Build.VERSION_CODES.M)
public class OtaUpdatePlugin implements FlutterPlugin, ActivityAware, EventChannel.StreamHandler,
        MethodChannel.MethodCallHandler, PluginRegistry.RequestPermissionsResultListener, ProgressListener {

    private static final String BYTES_DOWNLOADED = "BYTES_DOWNLOADED";
    private static final String BYTES_TOTAL = "BYTES_TOTAL";
    private static final String ERROR = "ERROR";
    private static final String ARG_URL = "url";
    private static final String ARG_HEADERS = "headers";
    private static final String ARG_FILENAME = "filename";
    private static final String ARG_CHECKSUM = "checksum";
    private static final String ARG_ANDROID_PROVIDER_AUTHORITY = "androidProviderAuthority";
    private static final String TAG = "FLUTTER OTA";
    private static final String DEFAULT_APK_NAME = "ota_update.apk";
    private static final String STREAM_CHANNEL = "sk.fourq.ota_update/stream";
    private static final String METHOD_CHANNEL = "sk.fourq.ota_update/method";

    private Context context;
    private Activity activity;
    private EventChannel.EventSink progressSink;
    private Handler handler;
    private String androidProviderAuthority;
    private BinaryMessenger messenger;
    private OkHttpClient client;

    private Call currentCall;
    private String downloadUrl;
    private JSONObject headers;
    private String filename;
    private String checksum;

    @Override
    public void onAttachedToEngine(FlutterPluginBinding binding) {
        initialize(binding.getApplicationContext(), binding.getBinaryMessenger());
        Log.d(TAG, "onAttachedToEngine");
    }

    @Override
    public void onDetachedFromEngine(FlutterPluginBinding binding) {
        Log.d(TAG, "onDetachedFromEngine");
    }

    @Override
    public void onAttachedToActivity(ActivityPluginBinding binding) {
        activity = binding.getActivity();
        binding.addRequestPermissionsResultListener(this);
        Log.d(TAG, "onAttachedToActivity");
    }

    @Override
    public void onDetachedFromActivityForConfigChanges() {
        Log.d(TAG, "onDetachedFromActivityForConfigChanges");
    }

    @Override
    public void onReattachedToActivityForConfigChanges(ActivityPluginBinding binding) {
        Log.d(TAG, "onReattachedToActivityForConfigChanges");
    }

    @Override
    public void onDetachedFromActivity() {
        Log.d(TAG, "onDetachedFromActivity");
        activity = null;
    }

    @Override
    public void onMethodCall(MethodCall call, MethodChannel.Result result) {
        Log.d(TAG, "onMethodCall " + call.method);
        if (call.method.equals("getAbi")) {
            result.success(Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "");
        } else if (call.method.equals("cancel")) {
            if (currentCall != null) {
                currentCall.cancel();
                currentCall = null;
                reportError(OtaStatus.CANCELED, "Call canceled", null);
            }
            result.success(null);
        } else {
            result.notImplemented();
        }
    }

    @Override
    public void onListen(Object arguments, EventChannel.EventSink events) {
        Log.d(TAG, "STREAM OPENED - onListen called");
        progressSink = events;

        // Defensive checks: arguments may be null or not a Map
        if (!(arguments instanceof Map)) {
            Log.e(TAG, "onListen: arguments is not a Map or is null");
            reportError(OtaStatus.INTERNAL_ERROR, "Invalid arguments for OTA (expected Map)", null);
            return;
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> args = (Map<String, Object>) arguments;

        // URL - mandatory
        Object urlObj = args.get(ARG_URL);
        if (urlObj == null) {
            Log.e(TAG, "onListen: missing 'url' argument");
            reportError(OtaStatus.INTERNAL_ERROR, "Missing 'url' argument", null);
            return;
        }
        downloadUrl = urlObj.toString().trim();
        if (downloadUrl.isEmpty()) {
            Log.e(TAG, "onListen: 'url' argument is empty after trim");
            reportError(OtaStatus.INTERNAL_ERROR, "Empty 'url' argument", null);
            return;
        }
        Log.d(TAG, "Download URL: " + downloadUrl);

        // Headers (optional) - expected to be a JSON string
        headers = null;
        Object headersObj = args.get(ARG_HEADERS);
        if (headersObj != null) {
            String headersJson = headersObj.toString();
            if (!headersJson.isEmpty()) {
                try {
                    headers = new JSONObject(headersJson);
                } catch (Exception e) {
                    Log.w(TAG, "onListen: headers JSON parse failed, ignoring headers. " + e.getMessage());
                    headers = null;
                }
            }
        }

        // Filename (optional)
        Object fileObj = args.get(ARG_FILENAME);
        filename = (fileObj != null && fileObj.toString().trim().length() > 0)
                ? fileObj.toString().trim()
                : DEFAULT_APK_NAME;

        // Checksum (optional)
        Object checksumObj = args.get(ARG_CHECKSUM);
        checksum = (checksumObj != null) ? checksumObj.toString().trim() : null;

        // Android provider authority (optional)
        Object authority = args.get(ARG_ANDROID_PROVIDER_AUTHORITY);
        androidProviderAuthority = (authority != null && authority.toString().trim().length() > 0)
                ? authority.toString().trim()
                : context.getPackageName() + ".ota_update_provider";

        Log.d(TAG, "Using authority: " + androidProviderAuthority);
        Log.d(TAG, "Filename: " + filename + ", checksum: " + (checksum == null ? "null" : "[REDACTED]"));

        boolean skipPerm = Build.VERSION.SDK_INT >= 33;

        if (skipPerm || ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED) {
            executeDownload();
        } else {
            if (activity == null) {
                reportError(OtaStatus.PERMISSION_NOT_GRANTED_ERROR, "Activity is null - cannot request permission", null);
                return;
            }
            ActivityCompat.requestPermissions(activity,
                    new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 0);
        }
    }

    @Override
    public void onCancel(Object o) {
        Log.d(TAG, "STREAM CLOSED - onCancel called");
        progressSink = null;
    }

    @Override
    public boolean onRequestPermissionsResult(int requestCode, String[] strings, int[] results) {
        Log.d(TAG, "REQUEST PERMISSIONS RESULT RECEIVED");
        if (requestCode == 0 && results != null && results.length > 0) {
            for (int r : results) {
                if (r != PackageManager.PERMISSION_GRANTED) {
                    reportError(OtaStatus.PERMISSION_NOT_GRANTED_ERROR, "Permission not granted", null);
                    return false;
                }
            }
            executeDownload();
            return true;
        } else {
            reportError(OtaStatus.PERMISSION_NOT_GRANTED_ERROR, "Permission not granted", null);
            return false;
        }
    }

    private void executeDownload() {
        try {
            if (currentCall != null) {
                reportError(OtaStatus.ALREADY_RUNNING_ERROR, "Already running", null);
                return;
            }

            String dataDir = context.getApplicationInfo().dataDir + "/files/ota_update";
            final String path = dataDir + "/" + filename;
            final Uri fileUri = Uri.parse("file://" + path);

            File file = new File(path);
            if (file.exists()) {
                if (!file.delete()) {
                    Log.w(TAG, "Warning: unable to delete old apk file before starting OTA");
                }
            } else {
                if (!file.getParentFile().exists()) {
                    if (!file.getParentFile().mkdirs()) {
                        reportError(OtaStatus.INTERNAL_ERROR, "Unable to create ota_update folder in internal storage", null);
                        return;
                    }
                }
            }

            Log.d(TAG, "DOWNLOAD STARTING to: " + path);
            Request.Builder req = new Request.Builder().url(downloadUrl);
            if (headers != null) {
                Iterator<String> keys = headers.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    String v = headers.optString(k, null);
                    if (v != null) req.addHeader(k, v);
                }
            }

            currentCall = client.newCall(req.build());
            currentCall.enqueue(new Callback() {
                @Override
                public void onFailure(@NotNull Call call, @NotNull IOException e) {
                    reportError(OtaStatus.DOWNLOAD_ERROR, e.getMessage(), e);
                    currentCall = null;
                }

                @Override
                public void onResponse(@NotNull Call call, @NotNull Response resp) throws IOException {
                    if (!resp.isSuccessful()) {
                        reportError(OtaStatus.DOWNLOAD_ERROR, "HTTP " + resp.code(), null);
                        currentCall = null;
                        return;
                    }
                    try {
                        BufferedSink sink = Okio.buffer(Okio.sink(file));
                        sink.writeAll(resp.body().source());
                        sink.close();
                    } catch (Exception ex) {
                        reportError(OtaStatus.DOWNLOAD_ERROR, ex.getMessage(), ex);
                        currentCall = null;
                        return;
                    }
                    onDownloadComplete(path, fileUri);
                    currentCall = null;
                }
            });

        } catch (Exception e) {
            reportError(OtaStatus.INTERNAL_ERROR, e.getMessage(), e);
            currentCall = null;
        }
    }

    private void onDownloadComplete(String path, Uri uri) {
        File file = new File(path);
        if (!file.exists()) {
            reportError(OtaStatus.DOWNLOAD_ERROR, "File missing", null);
            return;
        }

        if (checksum != null) {
            try {
                if (!Sha256ChecksumValidator.validateChecksum(checksum, file)) {
                    reportError(OtaStatus.CHECKSUM_ERROR, "Checksum mismatch", null);
                    return;
                }
            } catch (Exception ex) {
                reportError(OtaStatus.CHECKSUM_ERROR, ex.getMessage(), ex);
                return;
            }
        }

        handler.post(() -> executeInstallation(uri, file));
    }

    private void executeInstallation(Uri fileUri, File file) {
        try {
            Intent intent;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                Uri apkUri = FileProvider.getUriForFile(context, androidProviderAuthority, file);
                intent = new Intent(Intent.ACTION_INSTALL_PACKAGE);
                intent.setData(apkUri);
                intent.setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            } else {
                intent = new Intent(Intent.ACTION_VIEW);
                intent.setDataAndType(fileUri, "application/vnd.android.package-archive");
                intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }

            if (progressSink != null) {
                context.startActivity(intent);
                progressSink.success(Arrays.asList("" + OtaStatus.INSTALLING.ordinal(), ""));
                progressSink.endOfStream();
                progressSink = null;
            }
        } catch (Exception e) {
            reportError(OtaStatus.INTERNAL_ERROR, e.getMessage(), e);
        }
    }

    private void reportError(final OtaStatus status, final String message, final Exception e) {
        if (Looper.getMainLooper().isCurrentThread()) {
            Log.e(TAG, "ERROR: " + message, e);
            if (progressSink != null) {
                progressSink.error("" + status.ordinal(), message, null);
                progressSink = null;
            }
        } else {
            handler.post(() -> reportError(status, message, e));
        }
    }

    private void initialize(Context ctx, BinaryMessenger messenger) {
        this.context = ctx;
        this.messenger = messenger;

        handler = new Handler(ctx.getMainLooper()) {
            @Override
            public void handleMessage(Message msg) {
                if (progressSink != null) {
                    Bundle b = msg.getData();
                    if (b.containsKey(ERROR)) {
                        reportError(OtaStatus.DOWNLOAD_ERROR, b.getString(ERROR), null);
                    } else {
                        long d = b.getLong(BYTES_DOWNLOADED);
                        long t = b.getLong(BYTES_TOTAL);
                        progressSink.success(Arrays.asList("" + OtaStatus.DOWNLOADING.ordinal(),
                                "" + ((d * 100) / t)));
                    }
                }
            }
        };

        final EventChannel progressChannel = new EventChannel(messenger, STREAM_CHANNEL);
        progressChannel.setStreamHandler(this);

        final MethodChannel methodChannel = new MethodChannel(messenger, METHOD_CHANNEL);
        methodChannel.setMethodCallHandler(this);

        client = new OkHttpClient.Builder()
                .addNetworkInterceptor(chain -> {
                    Response resp = chain.proceed(chain.request());
                    return resp.newBuilder()
                            .body(new ProgressResponseBody(resp.body(), OtaUpdatePlugin.this))
                            .build();
                }).build();
    }

    @Override
    public void onDownloadProgress(long read, long total, boolean done) {
        if (done) {
            Log.d(TAG, "Download is complete");
        } else {
            if (total < 1) {
                Log.d(TAG, "Content-length header is missing. Cannot compute progress.");
            } else {
                if (progressSink != null) {
                    Message m = new Message();
                    Bundle b = new Bundle();
                    b.putLong(BYTES_DOWNLOADED, read);
                    b.putLong(BYTES_TOTAL, total);
                    m.setData(b);
                    handler.sendMessage(m);
                }
            }
        }
    }

    private enum OtaStatus {
        DOWNLOADING,
        INSTALLING,
        ALREADY_RUNNING_ERROR,
        PERMISSION_NOT_GRANTED_ERROR,
        INTERNAL_ERROR,
        DOWNLOAD_ERROR,
        CHECKSUM_ERROR,
        CANCELED
    }
}
