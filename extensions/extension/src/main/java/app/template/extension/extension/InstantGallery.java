package app.template.extension.extension;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * QuickSnap / Instant gallery picker for MessengerAMD 588.1.0.66.98.
 *
 * The patched Yyp.A1q(cPE, RrF, String) shutter entry calls shutter(camera, listener) before
 * starting the camera. When listener is Messenger's QuickSnap capture callback (a class holding
 * MsgrQuicksnapSendOperationOwner), the gallery is opened instead. The picked Bitmap is wrapped
 * in Messenger's LX/2Wr bitmap token and handed to the callback's stock Eut(LX/2Wr) method.
 */
public final class InstantGallery {
    private static final String TAG = "MessengerAmdGallery";
    private static final String QUICKSNAP_OWNER =
            "com.facebook.messaging.quicksnap.usecase.creation.undo.MsgrQuicksnapSendOperationOwner";
    private static final String GALLERY_BUTTON_TAG = "MessengerAmdGalleryButton";
    private static final String GALLERY_BUTTON_TEXT = "Thư viện";
    private static final int MAX_EDGE = 2048;
    private static final long MAX_SOURCE_PIXELS = 64_000_000L;
    private static final long GALLERY_REQUEST_TIMEOUT_MS = 4000L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static Context appContext;
    private static Object held;
    private static Executor work = background();
    private static int galleryGeneration;
    private static int pendingGalleryToken;

    private InstantGallery() {}

    private static Executor background() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), task -> {
                    Thread thread = new Thread(task, "MessengerAmdInstantGallery");
                    thread.setDaemon(true);
                    return thread;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static void say(Context context, String message) {
        if (context == null) return;
        MAIN.post(() -> Toast.makeText(context, message, Toast.LENGTH_LONG).show());
    }

    private static void failed(String what, Throwable error) {
        Log.e(TAG, what, error);
    }

    /**
     * Adds a small gallery action over the QuickSnap camera UI. Normal shutter taps keep using
     * Messenger's camera; tapping this button routes the next capture through the gallery picker.
     */
    public static void attachGalleryButton(Object fragment, View root) {
        if (!(root instanceof ViewGroup) || root.findViewWithTag(GALLERY_BUTTON_TAG) != null) return;
        root.post(() -> {
            try {
                if (!(root instanceof ViewGroup) || root.findViewWithTag(GALLERY_BUTTON_TAG) != null) return;
                Context context = root.getContext();
                if (context == null) return;
                TextView button = new TextView(context);
                button.setText(GALLERY_BUTTON_TEXT);
                button.setTextColor(Color.WHITE);
                button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                button.setGravity(Gravity.CENTER);
                button.setPadding(dp(context, 14), dp(context, 9), dp(context, 14), dp(context, 9));
                GradientDrawable background = new GradientDrawable();
                background.setColor(0xCC1C1C1E);
                background.setCornerRadius(dp(context, 22));
                background.setStroke(dp(context, 1), 0x66FFFFFF);
                button.setBackground(background);
                button.setElevation(dp(context, 6));
                button.setClickable(true);
                button.setFocusable(true);
                button.setContentDescription("Chọn ảnh từ thư viện");
                button.setTag(GALLERY_BUTTON_TAG);
                button.setOnClickListener(v -> requestGallery(fragment));
                FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                params.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
                params.setMarginEnd(dp(context, 14));
                ((ViewGroup) root).addView(button, params);
            } catch (Throwable error) {
                failed("Couldn't add gallery button", error);
            }
        });
    }

    private static int dp(Context context, int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics()));
    }

    private static void requestGallery(Object fragment) {
        if (fragment == null) return;
        final int token;
        synchronized (InstantGallery.class) {
            if (pendingGalleryToken != 0) return;
            token = ++galleryGeneration;
            pendingGalleryToken = token;
        }
        boolean started = false;
        try {
            started = triggerQuickSnapCapture(fragment);
        } catch (Throwable error) {
            failed("Couldn't start gallery capture", error);
        }
        if (!started) {
            synchronized (InstantGallery.class) {
                if (pendingGalleryToken == token) pendingGalleryToken = 0;
            }
            return;
        }
        MAIN.postDelayed(() -> {
            synchronized (InstantGallery.class) {
                if (pendingGalleryToken == token) pendingGalleryToken = 0;
            }
        }, GALLERY_REQUEST_TIMEOUT_MS);
    }

    /** Triggers Messenger's stock QuickSnap shutter setup (animation, operation, callback) reflectively. */
    private static boolean triggerQuickSnapCapture(Object fragment) throws Exception {
        Object audience = quickSnapAudience(fragment);
        Class<?> rpX = Class.forName("X.RpX");
        for (Method method : rpX.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers()) || !method.getName().equals("A03")) continue;
            Class<?>[] parameters = method.getParameterTypes();
            if (parameters.length != 2 || !parameters[0].isInstance(fragment)) continue;
            method.setAccessible(true);
            Object result = method.invoke(null, fragment, audience);
            return result instanceof Boolean && (Boolean) result;
        }
        throw new NoSuchMethodException("X.RpX.A03");
    }

    private static Object quickSnapAudience(Object fragment) {
        try {
            Class<?> rs6 = Class.forName("X.Rs6");
            for (Method method : rs6.getDeclaredMethods()) {
                if (!Modifier.isStatic(method.getModifiers()) || !method.getName().equals("A02")) continue;
                Class<?>[] parameters = method.getParameterTypes();
                if (parameters.length != 1 || !parameters[0].isInstance(fragment)) continue;
                method.setAccessible(true);
                return method.invoke(null, fragment);
            }
        } catch (Throwable ignored) {}
        try {
            Field field = fragment.getClass().getDeclaredField("A0j");
            field.setAccessible(true);
            return field.get(fragment);
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * Called at the start of Yyp.A1q(cPE listener, RrF logger, String mode). Normal shutter taps
     * return 0 immediately so Messenger's camera runs unchanged. Only the pending request from the
     * gallery button opens the picker and suppresses that camera capture.
     */
    public static int shutter(Object camera, Object listener) {
        try {
            synchronized (InstantGallery.class) {
                if (pendingGalleryToken == 0) return 0;
                pendingGalleryToken = 0;
            }
            if (!isQuickSnapListener(listener)) return 0;
            Context context = findContext(camera, listener);
            if (context == null) {
                failed("No context for gallery", new IllegalStateException("no context"));
                return 0;
            }
            Intent screen = screenIntent(context);
            if (screen == null) {
                say(context, "Không tìm thấy thư viện ảnh");
                return 0;
            }
            Object previous;
            synchronized (InstantGallery.class) {
                previous = held;
                held = listener;
            }
            if (previous != null && previous != listener) MAIN.post(() -> cleanup(previous));
            try {
                context.startActivity(screen.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (ActivityNotFoundException | SecurityException refused) {
                synchronized (InstantGallery.class) {
                    if (held == listener) held = null;
                }
                say(context, "Không mở được thư viện ảnh");
                return 0;
            }
            suspendCaptureTimeout(listener);
            Log.i(TAG, "instant_gallery: held QuickSnap capture and opened gallery");
            return 1;
        } catch (Throwable error) {
            failed("Couldn't open gallery", error);
            return 0;
        }
    }

    private static boolean isQuickSnapListener(Object listener) {
        if (listener == null) return false;
        try {
            for (Field field : listener.getClass().getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) &&
                        field.getType().getName().equals(QUICKSNAP_OWNER)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static Context findContext(Object camera, Object listener) {
        Context cached = appContext;
        if (cached != null) return cached;
        Context found = contextFromRuntime();
        if (found == null) found = scanContext(camera, 0, Collections.newSetFromMap(new IdentityHashMap<>()));
        if (found == null) found = scanContext(listener, 0, Collections.newSetFromMap(new IdentityHashMap<>()));
        if (found == null) {
            try {
                Class<?> activityThread = Class.forName("android.app.ActivityThread");
                Method currentApplication = activityThread.getDeclaredMethod("currentApplication");
                currentApplication.setAccessible(true);
                Object value = currentApplication.invoke(null);
                if (value instanceof Context) found = (Context) value;
            } catch (Throwable ignored) {}
        }
        if (found != null) {
            Context app = found.getApplicationContext();
            Context safe = app != null ? app : found;
            appContext = safe;
            return safe;
        }
        return null;
    }

    private static Context contextFromRuntime() {
        try {
            Class<?> runtime = Class.forName("com.facebook.Mei.core.MeiRuntime");
            try {
                Field contextField = runtime.getField("context");
                Object value = contextField.get(null);
                if (value instanceof Context) return (Context) value;
            } catch (Throwable ignored) {}
            try {
                Method current = runtime.getMethod("getCurrentActivity");
                Object value = current.invoke(null);
                if (value instanceof Context) return (Context) value;
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
        return null;
    }

    private static Context scanContext(Object root, int depth, Set<Object> seen) {
        if (root == null || depth > 3 || !seen.add(root)) return null;
        if (root instanceof Context) return (Context) root;
        if (root instanceof View) {
            Context context = ((View) root).getContext();
            if (context != null) return context;
        }
        if (root instanceof WeakReference) {
            return scanContext(((WeakReference<?>) root).get(), depth + 1, seen);
        }
        Package pkg = root.getClass().getPackage();
        String packageName = pkg == null ? "" : pkg.getName();
        if (packageName.startsWith("java.") || packageName.startsWith("android.")
                || packageName.startsWith("kotlin.")) return null;
        if (seen.size() > 160) return null;
        for (Field field : root.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) continue;
            String typeName = field.getType().getName();
            if (field.getType().isPrimitive() || typeName.startsWith("java.lang.")
                    || typeName.startsWith("java.util.")) continue;
            try {
                field.setAccessible(true);
                Object value = field.get(root);
                Context context = scanContext(value, depth + 1, seen);
                if (context != null) return context;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    static Intent screenIntent(Context context) {
        if (pickIntent(context) == null) return null;
        String own = context.getPackageName();
        Intent intent = new Intent().setClassName(own, InstantPickActivity.class.getName());
        ResolveInfo screen = context.getPackageManager().resolveActivity(intent, 0);
        if (screen == null || screen.activityInfo == null || !own.equals(screen.activityInfo.packageName))
            return null;
        return intent;
    }

    @android.annotation.SuppressLint("QueryPermissionsNeeded")
    static Intent pickIntent(Context context) {
        if (context == null) return null;
        PackageManager packages = context.getPackageManager();
        Intent photo = new Intent(Intent.ACTION_PICK).setType("image/*");
        if (packages.resolveActivity(photo, PackageManager.MATCH_DEFAULT_ONLY) != null) return photo;
        Intent content = new Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
                .addCategory(Intent.CATEGORY_OPENABLE);
        return packages.resolveActivity(content, PackageManager.MATCH_DEFAULT_ONLY) != null ? content : null;
    }

    static void picked(Context context, Uri uri, Runnable done) {
        work.execute(() -> {
            Bitmap photo;
            try {
                photo = fitted(decode(context, uri));
            } catch (IOException | RuntimeException | OutOfMemoryError unreadable) {
                failed("Couldn't read picked photo", unreadable);
                say(context, "Không đọc được ảnh");
                MAIN.post(() -> {
                    try {
                        canceled();
                    } finally {
                        done.run();
                    }
                });
                return;
            }
            MAIN.post(() -> {
                try {
                    Object listener;
                    synchronized (InstantGallery.class) {
                        listener = held;
                        held = null;
                    }
                    if (listener == null) {
                        photo.recycle();
                        return;
                    }
                    deliver(listener, photo);
                } finally {
                    done.run();
                }
            });
        });
    }

    static void canceled() {
        Object listener;
        synchronized (InstantGallery.class) {
            listener = held;
            held = null;
        }
        if (listener != null) MAIN.post(() -> cleanup(listener));
    }

    private static Object quickSnapFragment(Object listener) {
        try {
            for (Field field : listener.getClass().getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) ||
                        !WeakReference.class.isAssignableFrom(field.getType())) continue;
                field.setAccessible(true);
                Object rs1 = ((WeakReference<?>) field.get(listener)).get();
                if (rs1 == null) continue;
                for (Field inner : rs1.getClass().getDeclaredFields()) {
                    if (Modifier.isStatic(inner.getModifiers()) ||
                            !inner.getType().getName().endsWith(".MsgrQuicksnapComposerFragment")) continue;
                    inner.setAccessible(true);
                    Object fragment = inner.get(rs1);
                    if (fragment != null) return fragment;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * QuickSnap starts a 3 second timeout before opening the camera; cancel only its callback so a
     * long gallery pick doesn't cancel the operation. The fragment callback (A1I) stays intact so
     * the normal state update after S4K.Eut resets the UI through Rqn.A02.
     */
    private static void suspendCaptureTimeout(Object listener) {
        try {
            Object fragment = quickSnapFragment(listener);
            if (fragment == null) return;
            Field timeoutField = fragment.getClass().getDeclaredField("A0e");
            timeoutField.setAccessible(true);
            Object timeout = timeoutField.get(fragment);
            if (timeout == null) return;
            Field handlerField = timeout.getClass().getDeclaredField("A00");
            Field runnableField = timeout.getClass().getDeclaredField("A01");
            handlerField.setAccessible(true);
            runnableField.setAccessible(true);
            Object handler = handlerField.get(timeout);
            Object runnable = runnableField.get(timeout);
            if (handler instanceof Handler && runnable instanceof Runnable) {
                ((Handler) handler).removeCallbacks((Runnable) runnable);
            }
            timeoutField.set(fragment, null);
        } catch (Throwable error) {
            failed("Couldn't pause capture timeout", error);
        }
    }

    private static void resetQuickSnapUi(Object listener) {
        try {
            Object fragment = quickSnapFragment(listener);
            if (fragment == null) return;
            Class<?> rqn = Class.forName("X.Rqn");
            for (Method method : rqn.getDeclaredMethods()) {
                if (!Modifier.isStatic(method.getModifiers()) || !method.getName().equals("A02")) continue;
                Class<?>[] parameters = method.getParameterTypes();
                if (parameters.length == 1 && parameters[0].isInstance(fragment)) {
                    method.setAccessible(true);
                    method.invoke(null, fragment);
                    return;
                }
            }
        } catch (Throwable error) {
            failed("Couldn't reset QuickSnap UI", error);
        }
    }

    private static void cleanup(Object listener) {
        resetQuickSnapUi(listener);
        try {
            Method cancel = listener.getClass().getMethod("Eur");
            cancel.setAccessible(true);
            cancel.invoke(listener);
            Log.i(TAG, "instant_gallery: dropped held QuickSnap capture");
        } catch (Throwable error) {
            failed("Couldn't drop held capture", error);
        }
    }

    private static void deliver(Object listener, Bitmap photo) {
        Object wrapper = null;
        boolean delivered = false;
        try {
            wrapper = wrapBitmap(photo);
            Method handler = null;
            Class<?> wrapperType = wrapper.getClass();
            for (Method method : listener.getClass().getMethods()) {
                if (Modifier.isStatic(method.getModifiers()) || method.getReturnType() != void.class) continue;
                Class<?>[] parameters = method.getParameterTypes();
                if (parameters.length == 1 && parameters[0].isInstance(wrapper) &&
                        parameters[0] != Object.class) {
                    handler = method;
                    break;
                }
            }
            if (handler == null) throw new NoSuchMethodException("Eut(" + wrapperType.getName() + ")");
            handler.setAccessible(true);
            handler.invoke(listener, wrapper);
            delivered = true;
            Log.i(TAG, "instant_gallery: handed picked photo to QuickSnap");
        } catch (Throwable error) {
            failed("Couldn't hand picked photo to QuickSnap", error);
            if (!delivered) cleanup(listener);
        } finally {
            if (wrapper != null) {
                try {
                    Method close = wrapper.getClass().getMethod("close");
                    close.setAccessible(true);
                    close.invoke(wrapper);
                } catch (Throwable ignored) {}
            }
        }
    }

    /** Builds Messenger's reference-counted LX/2Wr bitmap token using LX/2Wr.A00(A05, bdF.A00, bitmap). */
    private static Object wrapBitmap(Bitmap photo) throws Exception {
        Class<?> wrapperType = Class.forName("X.2Wr");
        Field tokenField = wrapperType.getDeclaredField("A05");
        tokenField.setAccessible(true);
        Object token = tokenField.get(null);
        Class<?> scopeType = Class.forName("X.bdF");
        Field scopeField = scopeType.getDeclaredField("A00");
        scopeField.setAccessible(true);
        Object scope = scopeField.get(null);
        Method factory = null;
        for (Method method : wrapperType.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers()) || method.getParameterTypes().length != 3) continue;
            Class<?>[] parameters = method.getParameterTypes();
            if (!parameters[0].isInstance(token) || !parameters[1].isInstance(scope) ||
                    parameters[2] != Object.class || !wrapperType.isAssignableFrom(method.getReturnType())) continue;
            factory = method;
            break;
        }
        if (factory == null) throw new NoSuchMethodException("X.2Wr factory");
        factory.setAccessible(true);
        Object wrapper = factory.invoke(null, token, scope, photo);
        if (wrapper == null) throw new IllegalStateException("bitmap wrapper was null");
        return wrapper;
    }

    static Bitmap decode(Context context, Uri uri) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream input = open(context, uri)) { BitmapFactory.decodeStream(input, null, bounds); }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw new IOException("not a picture");
        if ((long) bounds.outWidth * bounds.outHeight > MAX_SOURCE_PIXELS)
            throw new IOException("too many pixels");
        int orientation = ExifInterface.ORIENTATION_NORMAL;
        try (InputStream input = open(context, uri)) {
            orientation = new ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (IOException | RuntimeException noExif) {}
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample(bounds.outWidth, bounds.outHeight, MAX_EDGE);
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap decoded;
        try (InputStream input = open(context, uri)) {
            decoded = BitmapFactory.decodeStream(input, null, options);
        }
        if (decoded == null) throw new IOException("not a picture");
        Bitmap upright = upright(decoded, orientation);
        if (upright != decoded) decoded.recycle();
        return upright;
    }

    private static InputStream open(Context context, Uri uri) throws IOException {
        InputStream input = context.getContentResolver().openInputStream(uri);
        if (input == null) throw new IOException("photo can't be opened");
        return input;
    }

    static int sample(int width, int height, int edge) {
        int longest = Math.max(width, height);
        int sample = 1;
        while (longest / (sample * 2) >= edge) sample *= 2;
        return sample;
    }

    static Bitmap upright(Bitmap source, int orientation) {
        int longest = Math.max(source.getWidth(), source.getHeight());
        float scale = longest > MAX_EDGE ? MAX_EDGE / (float) longest : 1f;
        Matrix matrix = new Matrix();
        matrix.setScale(scale, scale);
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: matrix.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_180: matrix.postRotate(180); break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: matrix.postScale(1, -1); break;
            case ExifInterface.ORIENTATION_TRANSPOSE: matrix.postRotate(90); matrix.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_90: matrix.postRotate(90); break;
            case ExifInterface.ORIENTATION_TRANSVERSE: matrix.postRotate(270); matrix.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_270: matrix.postRotate(270); break;
            default:
                if (scale == 1f) return source;
        }
        return Bitmap.createBitmap(source, 0, 0, source.getWidth(), source.getHeight(), matrix, true);
    }

    static Bitmap fitted(Bitmap pick) {
        DisplayMetrics screen = Resources.getSystem().getDisplayMetrics();
        int shortSide = Math.min(screen.widthPixels, screen.heightPixels);
        int longSide = Math.max(screen.widthPixels, screen.heightPixels);
        return fitted(pick, shortSide, longSide);
    }

    static Bitmap fitted(Bitmap pick, int width, int height) {
        if (width <= 0 || height <= 0) {
            width = pick.getWidth();
            height = pick.getHeight();
        }
        int longest = Math.max(width, height);
        if (longest > MAX_EDGE) {
            width = Math.max(1, Math.round(width * (float) MAX_EDGE / longest));
            height = Math.max(1, Math.round(height * (float) MAX_EDGE / longest));
        }
        Rect from;
        if ((long) pick.getWidth() * height > (long) pick.getHeight() * width) {
            int cut = (int) ((long) pick.getHeight() * width / height);
            from = new Rect((pick.getWidth() - cut) / 2, 0,
                    (pick.getWidth() - cut) / 2 + cut, pick.getHeight());
        } else {
            int cut = (int) ((long) pick.getWidth() * height / width);
            from = new Rect(0, (pick.getHeight() - cut) / 2,
                    pick.getWidth(), (pick.getHeight() - cut) / 2 + cut);
        }
        Bitmap shaped = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        new Canvas(shaped).drawBitmap(pick, from, new Rect(0, 0, width, height),
                new Paint(Paint.FILTER_BITMAP_FLAG));
        pick.recycle();
        return shaped;
    }
}
