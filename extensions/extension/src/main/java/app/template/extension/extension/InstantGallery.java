package app.template.extension.extension;

import android.app.Activity;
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
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.Toast;

import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * QuickSnap / Instant gallery picker for MessengerAMD 588.1.0.66.98.
 *
 * A separate small gallery button is added to the live QuickSnap camera box. Tapping it opens
 * the gallery without creating any Messenger capture operation, so cancelling is silent. After
 * a photo is picked, we wait for the composer's onResume/camera restore to settle, arm the bitmap
 * and start the stock capture flow through RpY.A03. The Yyp.A1q hook then feeds the picked bitmap
 * to the stock listener (S4K.Eut) on the next main-loop turn, just like an async camera result,
 * and completes the camera callback (Yyp.A08.Eus). Normal shutter captures have no armed photo,
 * so the hook returns 0 and stock code runs untouched.
 */
public final class InstantGallery {
    private static final String TAG = "MessengerAmdGallery";
    private static final String QUICKSNAP_OWNER =
            "com.facebook.messaging.quicksnap.usecase.creation.undo.MsgrQuicksnapSendOperationOwner";
    private static final String GALLERY_BUTTON_TAG = "MessengerAmdGalleryButton";
    private static final int ID_CAMERA_BOX = 0x7f0b0c5f;
    private static final int ID_CAPTURE_ROW = 0x7f0b038d;
    private static final int MAX_EDGE = 2048;
    private static final long MAX_SOURCE_PIXELS = 64_000_000L;
    private static final int MAX_READY_ATTEMPTS = 160;
    private static final int READY_SETTLE_TICKS = 8;
    private static final long READY_POLL_MS = 50L;
    private static final long HANDOFF_MS = 4000L;
    private static final long ARMED_TIMEOUT_MS = 2500L;
    private static final long BUTTON_POLL_MS = 150L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static Context appContext;
    private static Executor work = background();

    // Picker/arming state, guarded by InstantGallery.class.
    private static int tokenSequence;
    private static int activeToken;
    private static WeakReference<Object> pickFragmentRef;
    private static boolean busy;
    private static WeakReference<Object> armedFragmentRef;
    private static Bitmap armedPhoto;
    private static int armedToken;
    private static boolean handingOff;
    private static long handoffUntil;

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

    private static int dp(Context context, int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics()));
    }

    /**
     * Adds the round gallery button to the QuickSnap camera box, bottom-left, mirroring the stock
     * bottom-right control. Visibility follows the live camera state (hidden during review,
     * caption editing, flash warm-up, or while our picker/capture handoff is in progress).
     */
    public static void attachGalleryButton(Object fragment, View root) {
        if (!(root instanceof ViewGroup) || root.findViewWithTag(GALLERY_BUTTON_TAG) != null) return;
        root.post(() -> {
            try {
                if (!(root instanceof ViewGroup) || root.findViewWithTag(GALLERY_BUTTON_TAG) != null) return;
                Context context = root.getContext();
                if (context == null) return;
                Context app = context.getApplicationContext();
                if (app != null) appContext = app;
                View cameraBox = root.findViewById(ID_CAMERA_BOX);
                if (!(cameraBox instanceof ViewGroup)) cameraBox = root;
                View captureRow = root.findViewById(ID_CAPTURE_ROW);

                ImageView button = new ImageView(context);
                button.setImageResource(android.R.drawable.ic_menu_gallery);
                button.setColorFilter(Color.WHITE);
                button.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                int padding = dp(context, 8);
                button.setPadding(padding, padding, padding, padding);
                GradientDrawable background = new GradientDrawable();
                background.setShape(GradientDrawable.OVAL);
                background.setColor(0x66000000);
                background.setStroke(dp(context, 1), 0x55FFFFFF);
                button.setBackground(background);
                button.setElevation(dp(context, 2));
                button.setClickable(true);
                button.setFocusable(true);
                button.setContentDescription("Chọn ảnh từ thư viện");
                button.setTag(GALLERY_BUTTON_TAG);
                button.setVisibility(View.GONE);
                button.setOnClickListener(v -> beginGalleryPick(fragment, button));

                int size = dp(context, 40);
                int margin = dp(context, 36);
                FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(size, size);
                params.gravity = Gravity.BOTTOM | Gravity.START;
                params.setMargins(margin, 0, margin, margin);
                ((ViewGroup) cameraBox).addView(button, params);
                watchButton(button, fragment, captureRow);
            } catch (Throwable error) {
                failed("Couldn't add gallery button", error);
            }
        });
    }

    private static void watchButton(ImageView button, Object fragment, View captureRow) {
        Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (button.getParent() == null) return;
                boolean live = isCameraLive(fragment);
                boolean idle;
                synchronized (InstantGallery.class) {
                    if (handingOff && (!live || SystemClock.uptimeMillis() >= handoffUntil)) {
                        handingOff = false;
                    }
                    idle = !busy && !handingOff;
                }
                boolean visible = idle
                        && isFragmentResumed(fragment)
                        && live
                        && !getBooleanField(fragment, "A1v")
                        && isCameraReady(fragment)
                        && (captureRow == null ||
                        (captureRow.getVisibility() == View.VISIBLE && captureRow.getAlpha() > 0.01f));
                int desired = visible ? View.VISIBLE : View.GONE;
                if (button.getVisibility() != desired) button.setVisibility(desired);
                button.postDelayed(this, BUTTON_POLL_MS);
            }
        };
        button.post(tick);
    }

    private static void beginGalleryPick(Object fragment, View anchor) {
        final int token;
        synchronized (InstantGallery.class) {
            if (busy) return;
            token = ++tokenSequence;
            busy = true;
            activeToken = token;
            pickFragmentRef = new WeakReference<>(fragment);
        }
        Context context = anchor.getContext();
        Intent screen = context == null ? null : screenIntent(context);
        if (screen == null) {
            finishActive(token);
            say(context != null ? context : appContext, "Không tìm thấy thư viện ảnh");
            return;
        }
        try {
            if (!(context instanceof Activity)) screen.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(screen);
        } catch (ActivityNotFoundException | SecurityException refused) {
            finishActive(token);
            say(context, "Không mở được thư viện ảnh");
        }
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
            Bitmap photo = null;
            try {
                photo = fitted(decode(context, uri));
            } catch (IOException | RuntimeException | OutOfMemoryError unreadable) {
                failed("Couldn't read picked photo", unreadable);
            }
            final Bitmap result = photo;
            MAIN.post(() -> {
                Object fragment;
                int token;
                synchronized (InstantGallery.class) {
                    token = activeToken;
                    WeakReference<Object> ref = pickFragmentRef;
                    fragment = ref != null ? ref.get() : null;
                    pickFragmentRef = null;
                }
                if (result == null) {
                    if (token != 0) say(context, "Không đọc được ảnh");
                    try {
                        done.run();
                    } finally {
                        finishActive(token);
                    }
                    return;
                }
                done.run();
                if (fragment == null || token == 0) {
                    result.recycle();
                    finishActive(token);
                    return;
                }
                waitForCapture(fragment, result, token, 0, 0);
            });
        });
    }

    static void canceled() {
        Bitmap pending = null;
        synchronized (InstantGallery.class) {
            activeToken = 0;
            pickFragmentRef = null;
            busy = false;
            pending = armedPhoto;
            armedPhoto = null;
            armedFragmentRef = null;
            armedToken = 0;
        }
        if (pending != null) pending.recycle();
    }

    private static void finishActive(int token) {
        synchronized (InstantGallery.class) {
            if (token == 0 || activeToken != token) return;
            activeToken = 0;
            pickFragmentRef = null;
            busy = false;
        }
    }

    private static void waitForCapture(Object fragment, Bitmap photo, int token, int attempt, int settled) {
        synchronized (InstantGallery.class) {
            if (activeToken != token) {
                photo.recycle();
                return;
            }
        }
        boolean ready = isFragmentResumed(fragment)
                && !getBooleanField(fragment, "A1v")
                && isCameraLive(fragment)
                && isCameraReady(fragment);
        if (ready) {
            if (settled + 1 < READY_SETTLE_TICKS) {
                MAIN.postDelayed(() -> waitForCapture(fragment, photo, token, attempt + 1, settled + 1), READY_POLL_MS);
                return;
            }
            synchronized (InstantGallery.class) {
                if (activeToken != token || armedPhoto != null) {
                    photo.recycle();
                    return;
                }
                armedPhoto = photo;
                armedFragmentRef = new WeakReference<>(fragment);
                armedToken = token;
            }
            boolean triggered = false;
            try {
                triggered = triggerQuickSnapCapture(fragment);
            } catch (Throwable error) {
                failed("Couldn't start gallery capture", error);
            }
            if (!triggered || !getBooleanField(fragment, "A1v")) {
                disarm(token, true);
                return;
            }
            MAIN.postDelayed(() -> disarm(token, true), ARMED_TIMEOUT_MS);
            return;
        }
        if (attempt >= MAX_READY_ATTEMPTS) {
            photo.recycle();
            finishActive(token);
            return;
        }
        MAIN.postDelayed(() -> waitForCapture(fragment, photo, token, attempt + 1, 0), READY_POLL_MS);
    }

    private static void disarm(int token, boolean recycle) {
        Bitmap pending = null;
        synchronized (InstantGallery.class) {
            if (armedToken != token) return;
            pending = armedPhoto;
            armedPhoto = null;
            armedFragmentRef = null;
            armedToken = 0;
            if (activeToken == token) {
                activeToken = 0;
                pickFragmentRef = null;
                busy = false;
            }
        }
        if (recycle && pending != null) pending.recycle();
        if (recycle) endHandoff();
    }

    /** Calls the stock QuickSnap capture entry that handles normal, dial, and reply modes. */
    private static boolean triggerQuickSnapCapture(Object fragment) throws Exception {
        Object audience = quickSnapAudience(fragment);
        if (audience == null && !isAudienceDialActive(fragment)) return false;
        Class<?> rpY = Class.forName("X.RpY");
        for (Method method : rpY.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers()) || !method.getName().equals("A03")) continue;
            Class<?>[] parameters = method.getParameterTypes();
            if (parameters.length != 2 || !parameters[0].isInstance(fragment)) continue;
            method.setAccessible(true);
            method.invoke(null, fragment, audience);
            return true;
        }
        throw new NoSuchMethodException("X.RpY.A03");
    }

    private static boolean isAudienceDialActive(Object fragment) {
        Object dialHost = getFieldOrNull(fragment, "A0R");
        if (dialHost == null) return false;
        Object dial = getFieldOrNull(dialHost, "A0D");
        return dial != null && getBooleanField(dial, "A0A");
    }

    private static Object quickSnapAudience(Object fragment) {
        try {
            Class<?> rs6 = Class.forName("X.Rs6");
            for (Method method : rs6.getDeclaredMethods()) {
                if (!Modifier.isStatic(method.getModifiers()) || !method.getName().equals("A02")) continue;
                Class<?>[] parameters = method.getParameterTypes();
                if (parameters.length != 1 || !parameters[0].isInstance(fragment)) continue;
                method.setAccessible(true);
                Object audience = method.invoke(null, fragment);
                if (audience != null) return audience;
                break;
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
     * Called at the start of Yyp.A1q(cPE listener, RrF logger, String mode). With no armed photo
     * this immediately returns 0 so normal shutter capture runs stock code unchanged. With an
     * armed photo matching this camera it suppresses the camera capture, feeds the picked Bitmap
     * to the S4K listener exactly like the stock result callback, finishes the camera callback
     * (Yyp.A08.Eus), and returns 1.
     */
    public static int shutter(Object camera, Object listener) {
        Bitmap photo = null;
        synchronized (InstantGallery.class) {
            if (armedPhoto != null && armedFragmentRef != null) {
                Object target = armedFragmentRef.get();
                if (target == null) {
                    Bitmap stale = armedPhoto;
                    armedPhoto = null;
                    armedFragmentRef = null;
                    armedToken = 0;
                    if (activeToken != 0) {
                        activeToken = 0;
                        pickFragmentRef = null;
                        busy = false;
                    }
                    if (stale != null) stale.recycle();
                } else {
                    Object targetCamera = getFieldOrNull(target, "A0i");
                    if (targetCamera == camera) {
                        photo = armedPhoto;
                        int token = armedToken;
                        armedPhoto = null;
                        armedFragmentRef = null;
                        armedToken = 0;
                        if (activeToken == token) {
                            activeToken = 0;
                            pickFragmentRef = null;
                            busy = false;
                        }
                    }
                }
            }
        }
        if (photo == null) return 0;
        synchronized (InstantGallery.class) {
            handingOff = true;
            handoffUntil = SystemClock.uptimeMillis() + HANDOFF_MS;
        }
        if (!isQuickSnapListener(listener)) {
            endHandoff();
            photo.recycle();
            say(appContext, "Không thể gửi ảnh lúc này");
            return 1;
        }
        final Bitmap pickedPhoto = photo;
        MAIN.post(() -> deliverArmed(camera, listener, pickedPhoto));
        return 1;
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

    private static void deliverArmed(Object camera, Object listener, Bitmap photo) {
        Object wrapper = null;
        try {
            wrapper = wrapBitmap(photo);
            Method handler = null;
            Class<?> wrapperType = wrapper.getClass();
            for (Method method : listener.getClass().getMethods()) {
                if (Modifier.isStatic(method.getModifiers()) || method.getReturnType() != void.class) continue;
                if (!method.getName().equals("Eut")) continue;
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
            Log.i(TAG, "instant_gallery: handed picked photo to QuickSnap");
        } catch (Throwable error) {
            failed("Couldn't hand picked photo to QuickSnap", error);
            say(appContext, "Không thể gửi ảnh lúc này");
            endHandoff();
            if (wrapper == null) photo.recycle();
        } finally {
            if (wrapper != null) closeWrapper(wrapper);
            finishCameraCallback(camera);
        }
    }

    private static void closeWrapper(Object wrapper) {
        try {
            Method close = wrapper.getClass().getMethod("close");
            close.setAccessible(true);
            close.invoke(wrapper);
        } catch (Throwable ignored) {}
    }

    private static void finishCameraCallback(Object camera) {
        try {
            Object callback = getFieldOrNull(camera, "A08");
            if (callback == null) return;
            Method eus = callback.getClass().getMethod("Eus");
            eus.setAccessible(true);
            eus.invoke(callback);
        } catch (Throwable error) {
            failed("Couldn't finish camera callback", error);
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
            if (factory == null || method.getName().equals("A00")) factory = method;
            if (method.getName().equals("A00")) break;
        }
        if (factory == null) throw new NoSuchMethodException("X.2Wr factory");
        factory.setAccessible(true);
        Object wrapper = factory.invoke(null, token, scope, photo);
        if (wrapper == null) throw new IllegalStateException("bitmap wrapper was null");
        return wrapper;
    }

    private static boolean isFragmentResumed(Object fragment) {
        if (fragment == null) return false;
        try {
            Method resumed = fragment.getClass().getMethod("isResumed");
            return Boolean.TRUE.equals(resumed.invoke(fragment));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isCameraReady(Object fragment) {
        try {
            Object yyp = getFieldOrNull(fragment, "A0i");
            if (yyp == null) return false;
            Object cam = getFieldOrNull(yyp, "A05");
            if (cam == null) return false;
            for (Method method : yyp.getClass().getDeclaredMethods()) {
                if (!Modifier.isStatic(method.getModifiers()) || !method.getName().equals("A0p")) continue;
                Class<?>[] parameters = method.getParameterTypes();
                if (parameters.length != 2 || !parameters[0].isInstance(cam) || !parameters[1].isInstance(yyp))
                    continue;
                method.setAccessible(true);
                Object result = method.invoke(null, cam, yyp);
                return result instanceof Boolean && (Boolean) result;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void endHandoff() {
        synchronized (InstantGallery.class) {
            handingOff = false;
            handoffUntil = 0L;
        }
    }

    /** True while QuickSnap is on its live camera screen (QS4.A0R), not in review. */
    private static boolean isCameraLive(Object fragment) {
        Object holder = getFieldOrNull(fragment, "A2v");
        if (holder == null) return true;
        Object state = invokeNoArg(holder, "getValue");
        if (state == null) return true;
        Object value = getFieldOrNull(state, "A0R");
        return !(value instanceof Boolean) || (Boolean) value;
    }

    private static Object invokeNoArg(Object target, String name) {
        if (target == null) return null;
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Method method = type.getDeclaredMethod(name);
                method.setAccessible(true);
                return method.invoke(target);
            } catch (NoSuchMethodException missing) {
                // keep looking in superclasses
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static Object getFieldOrNull(Object target, String name) {
        if (target == null) return null;
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean getBooleanField(Object target, String name) {
        Object value = getFieldOrNull(target, name);
        return value instanceof Boolean && (Boolean) value;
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
