package com.neeraj.googleoled;

import android.app.Activity;
import android.app.Application;
import android.app.UiModeManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Resources;
import android.content.res.TypedArray;
import android.graphics.Bitmap;
import android.graphics.BlendMode;
import android.graphics.BlendModeColorFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.TextView;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public final class OledHook implements IXposedHookLoadPackage {

    private static final String TAG = "[GoogleOLEDMono] ";

    private static final String PKG_SEARCH   = "com.google.android.googlequicksearchbox";
    private static final String PKG_PLAY     = "com.android.vending";
    private static final String PKG_MESSAGES = "com.google.android.apps.messaging";
    private static final String PKG_TV       = "com.google.android.videos";

    private static final int OLED_BLACK       = 0xFF000000;
    private static final int ELEVATED_CARD    = 0xFF121212;
    private static final int ELEVATED_SEARCH  = 0xFF141414;
    private static final int OUTLINE_MONO     = 0xFF2E2E2E;
    private static final int ON_ACCENT_DARK   = 0xFF0A0A0A;

    private static final int CACHE_VALUE_REMAP = 0x00000001;
    private static final int CACHE_KEEP_ORIG   = 0x00000002;

    // Live ColorBlendr monochrome accent ramp (read once before hooks attach)
    private static volatile int sAccentLight     = 0xFFD4D4D4; // system_accent1_200
    private static volatile int sAccentMid       = 0xFFA8A8A8; // system_accent1_300
    private static volatile int sAccentBoxBorder = 0xFF4C4C4C; // crisp SERP box border
    private static volatile int sAccentContainer = 0xFF2E2E2E; // system_accent1_700

    private static volatile boolean sNightMode   = true;
    private static volatile boolean sIsSearchApp = false;

    private static final AtomicInteger sHooksOk   = new AtomicInteger(0);
    private static final AtomicInteger sHooksFail = new AtomicInteger(0);
    private static final AtomicBoolean sLoggedRemap   = new AtomicBoolean(false);
    private static final AtomicBoolean sLoggedWebView = new AtomicBoolean(false);
    private static final AtomicBoolean sLoggedSerp    = new AtomicBoolean(false);
    private static final AtomicBoolean sLoggedJsRes   = new AtomicBoolean(false);
    private static final AtomicBoolean sLoggedErr     = new AtomicBoolean(false);

    private static final ThreadLocal<Boolean> sInOurEvalJs = new ThreadLocal<>();
    private static final WeakHashMap<WebView, Long> sLastInjectMs = new WeakHashMap<>();

    private static final ConcurrentHashMap<Integer, Integer> sResCache = new ConcurrentHashMap<>(512);
    private static final Set<Class<?>> sHookedWebClients =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Set<Class<?>> sHookedChromeClients =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    private static Method sWebViewEvalJsMethod;
    private static XC_MethodHook sClientInjectHook;
    private static XC_MethodHook sChromeProgressHook;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        final String pkg = lpparam.packageName;
        final String proc = lpparam.processName != null ? lpparam.processName : pkg;

        if (!shouldHookProcess(pkg, proc)) {
            return;
        }

        sIsSearchApp = PKG_SEARCH.equals(pkg);

        // Read live ColorBlendr monochrome accents BEFORE attaching Resources hooks
        loadColorBlendrMonochromeAccents();

        hookUiModeTracking();
        hookResourcesAndTheme();
        hookColorStateLists();
        hookWindowAndViews();
        hookDrawablesAndFilters();
        hookPaintAndCanvas();

        if (sIsSearchApp) {
            hookSearchWebView();
        }

        XposedBridge.log(TAG + "v1.4 active in " + proc
                + " (ok=" + sHooksOk.get() + " fail=" + sHooksFail.get()
                + " accent=" + hexRgb(sAccentLight)
                + " border=" + hexRgb(sAccentBoxBorder) + ")");
    }

    private static boolean shouldHookProcess(String pkg, String proc) {
        if (PKG_SEARCH.equals(pkg)) {
            return proc.equals(PKG_SEARCH)
                    || proc.equals(PKG_SEARCH + ":googleapp")
                    || proc.equals(PKG_SEARCH + ":search")
                    || proc.equals(PKG_SEARCH + ":assistant");
        }
        if (PKG_PLAY.equals(pkg)) {
            return proc.equals(PKG_PLAY);
        }
        if (PKG_MESSAGES.equals(pkg)) {
            return proc.equals(PKG_MESSAGES)
                    || proc.equals(PKG_MESSAGES + ":locationsharing.messagingextension.bubbles");
        }
        return PKG_TV.equals(pkg) && proc.equals(PKG_TV);
    }

    private static void safeHookMethod(Class<?> cls, String name, Object... paramsAndCallback) {
        try {
            XposedHelpers.findAndHookMethod(cls, name, paramsAndCallback);
            sHooksOk.incrementAndGet();
        } catch (Throwable t) {
            sHooksFail.incrementAndGet();
            XposedBridge.log(TAG + "WARN hook failed: " + cls.getSimpleName() + "." + name + " -> " + t.getClass().getSimpleName());
        }
    }

    private static void safeHookCtor(Class<?> cls, Object... paramsAndCallback) {
        try {
            XposedHelpers.findAndHookConstructor(cls, paramsAndCallback);
            sHooksOk.incrementAndGet();
        } catch (Throwable t) {
            sHooksFail.incrementAndGet();
            XposedBridge.log(TAG + "WARN ctor hook failed: " + cls.getSimpleName() + " -> " + t.getClass().getSimpleName());
        }
    }

    private static void safeHookAllMethods(Class<?> cls, String name, XC_MethodHook hook) {
        try {
            Set<?> unhooks = XposedBridge.hookAllMethods(cls, name, hook);
            if (unhooks != null && !unhooks.isEmpty()) {
                sHooksOk.incrementAndGet();
            } else {
                sHooksFail.incrementAndGet();
                XposedBridge.log(TAG + "WARN 0 methods matched: " + cls.getSimpleName() + "." + name);
            }
        } catch (Throwable t) {
            sHooksFail.incrementAndGet();
            XposedBridge.log(TAG + "WARN hookAll failed: " + cls.getSimpleName() + "." + name + " -> " + t.getClass().getSimpleName());
        }
    }

    private static void syncNightModeFromSystem(Context ctx) {
        if (ctx == null) return;
        try {
            UiModeManager umm = (UiModeManager) ctx.getSystemService(Context.UI_MODE_SERVICE);
            if (umm != null) {
                sNightMode = (umm.getNightMode() != UiModeManager.MODE_NIGHT_NO);
            }
        } catch (Throwable ignored) {
            sNightMode = true;
        }
    }

    private static void hookUiModeTracking() {
        safeHookMethod(Application.class, "onCreate", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                syncNightModeFromSystem((Application) param.thisObject);
            }
        });
    }

    private static void loadColorBlendrMonochromeAccents() {
        try {
            Resources sys = Resources.getSystem();
            sAccentLight     = toMonochrome(sys.getColor(android.R.color.system_accent1_200, null), 0xFFD4D4D4);
            sAccentMid       = toMonochrome(sys.getColor(android.R.color.system_accent1_300, null), 0xFFA8A8A8);
            sAccentContainer = toMonochrome(sys.getColor(android.R.color.system_accent1_700, null), 0xFF2E2E2E);
            int rawBorder    = toMonochrome(sys.getColor(android.R.color.system_accent1_600, null), 0xFF4C4C4C);
            int by = rawBorder & 0xFF;
            if (by < 0x3C) by = 0x46;
            else if (by > 0x60) by = 0x56;
            sAccentBoxBorder = 0xFF000000 | (by << 16) | (by << 8) | by;
        } catch (Throwable ignored) {
            // Keep verified ColorBlendr monochrome defaults
        }
    }

    private static int toMonochrome(int color, int fallback) {
        int r = (color >>> 16) & 0xFF;
        int g = (color >>> 8) & 0xFF;
        int b = color & 0xFF;
        int max = Math.max(r, Math.max(g, b));
        int min = Math.min(r, Math.min(g, b));
        if (max - min <= 8) {
            return 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        int y = (299 * r + 587 * g + 114 * b) / 1000;
        if (y <= 0 || y >= 255) return fallback;
        return 0xFF000000 | (y << 16) | (y << 8) | y;
    }

    private static int remapColor(int color, boolean remapDarkSurfaces) {
        final int alpha = color & 0xFF000000;
        if (alpha == 0) return color;

        final int rgb = color & 0x00FFFFFF;
        if (rgb == 0x000000 || rgb == 0xFFFFFF) return color;

        final int r = (rgb >>> 16) & 0xFF;
        final int g = (rgb >>> 8) & 0xFF;
        final int b = rgb & 0xFF;

        final int max = (r >= g) ? Math.max(r, b) : Math.max(g, b);
        final int min = (r <= g) ? Math.min(r, b) : Math.min(g, b);
        final int delta = max - min;

        // 1. Dark near-neutral surfaces -> #000000 canvas or #121212/#141414 elevated cards/pills
        if (remapDarkSurfaces && delta <= 16 && max <= 60) {
            int out = color;
            if (sIsSearchApp) {
                if (max <= 38) out = alpha;
                else if (max <= 58) out = alpha | (ELEVATED_SEARCH & 0x00FFFFFF);
            } else {
                if (max <= 25) out = alpha;
                else if (max <= 48) out = alpha | (ELEVATED_CARD & 0x00FFFFFF);
            }
            if (out != color && sLoggedRemap.compareAndSet(false, true)) {
                XposedBridge.log(TAG + "native remap active (" + hexRgb(color) + " -> " + hexRgb(out) + ")");
            }
            return out;
        }

        // 2. Google / Play / Messages UI blues (195..240 deg) -> live ColorBlendr monochrome ramp
        if (delta >= 18 && b > g && g >= r && ((b - g) * 4 >= (b - r))) {
            final int y = (299 * r + 587 * g + 114 * b) / 1000;
            final int monoRgb;
            if (y >= 150) {
                monoRgb = sAccentLight & 0x00FFFFFF;
            } else if (y >= 95) {
                monoRgb = sAccentMid & 0x00FFFFFF;
            } else if (y >= 40) {
                monoRgb = sAccentContainer & 0x00FFFFFF;
            } else if (y >= 24 && b < 90) {
                monoRgb = 0x000000;
            } else {
                monoRgb = ON_ACCENT_DARK & 0x00FFFFFF;
            }
            int out = alpha | monoRgb;
            if (out != color && sLoggedRemap.compareAndSet(false, true)) {
                XposedBridge.log(TAG + "native remap active (" + hexRgb(color) + " -> " + hexRgb(out) + ")");
            }
            return out;
        }

        return color;
    }

    private static int resolveNamedResource(Resources res, int resId) {
        if (resId == 0) return CACHE_VALUE_REMAP;
        Integer cached = sResCache.get(resId);
        if (cached != null) return cached;

        int decision = CACHE_VALUE_REMAP;
        try {
            if ((resId >>> 24) == 0x7F) {
                String name = res.getResourceEntryName(resId);
                if (name != null) {
                    decision = classifyTokenName(name);
                }
            }
        } catch (Throwable ignored) {
            decision = CACHE_VALUE_REMAP;
        }

        sResCache.put(resId, decision);
        return decision;
    }

    private static int classifyTokenName(String n) {
        if (n.contains("error") || n.contains("yellow") || n.contains("green") || n.contains("red")) {
            return CACHE_KEEP_ORIG;
        }

        if (n.equals("gm3_sys_color_dark_background")
                || n.equals("gm3_sys_color_dark_surface")
                || n.equals("gm3_sys_color_dark_surface_dim")
                || n.equals("gm3_dark_default_color_surface")
                || n.equals("gm3_dark_legacy_color_surface")
                || n.equals("m3_sys_color_dark_background")
                || n.equals("m3_sys_color_dark_surface")
                || n.equals("m3_sys_color_dark_surface_dim")
                || n.contains("surface_container_lowest")
                || (n.contains("dark") && n.contains("surface_container_low"))) {
            return OLED_BLACK;
        }

        if (n.contains("dark") && n.contains("surface_container_high")) {
            return sIsSearchApp ? 0xFF1A1A1A : 0xFF181818;
        }
        if (n.contains("dark") && n.contains("surface_container")) {
            return sIsSearchApp ? ELEVATED_SEARCH : ELEVATED_CARD;
        }

        if (n.equals("gm3_sys_color_dark_primary")
                || n.equals("gm3_dark_default_color_primary")
                || n.equals("m3_sys_color_dark_primary")) {
            return sAccentLight;
        }
        if (n.equals("gm3_sys_color_dark_on_primary")
                || n.equals("gm3_sys_color_dark_on_secondary")
                || n.equals("gm3_sys_color_dark_on_tertiary")
                || n.equals("m3_sys_color_dark_on_primary")
                || n.equals("m3_sys_color_dark_on_secondary")
                || n.equals("m3_sys_color_dark_on_tertiary")) {
            return ON_ACCENT_DARK;
        }
        if (n.equals("gm3_sys_color_dark_secondary")
                || n.equals("gm3_sys_color_dark_tertiary")
                || n.equals("gm3_dark_default_color_tertiary")
                || n.equals("m3_sys_color_dark_secondary")
                || n.equals("m3_sys_color_dark_tertiary")) {
            return sAccentMid;
        }
        if (n.equals("gm3_sys_color_dark_outline")
                || n.equals("gm3_dark_default_color_outline")
                || n.equals("m3_sys_color_dark_outline")
                || n.equals("bugle_color_outline_variant")) {
            return OUTLINE_MONO;
        }
        if (n.contains("dark") && (n.contains("primary_container") || n.contains("secondary_container"))) {
            return sAccentContainer;
        }

        return CACHE_VALUE_REMAP;
    }

    // -------------------------------------------------------------------------
    // Layer 1: Resources & TypedArray
    // -------------------------------------------------------------------------
    private static void hookResourcesAndTheme() {
        XC_MethodHook getColorHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                Object resObj = param.getResult();
                if (!(resObj instanceof Integer)) return;
                int orig = (Integer) resObj;
                int id = (Integer) param.args[0];

                int named = resolveNamedResource((Resources) param.thisObject, id);
                if (named == CACHE_KEEP_ORIG) return;
                if (named != CACHE_VALUE_REMAP) {
                    int out = (orig & 0xFF000000) | (named & 0x00FFFFFF);
                    if (out != orig) param.setResult(out);
                    return;
                }

                int mapped = remapColor(orig, true);
                if (mapped != orig) param.setResult(mapped);
            }
        };

        safeHookMethod(Resources.class, "getColor", int.class, Resources.Theme.class, getColorHook);
        safeHookMethod(Resources.class, "getColor", int.class, getColorHook);

        safeHookMethod(TypedArray.class, "getColor", int.class, int.class, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                Object resObj = param.getResult();
                if (!(resObj instanceof Integer)) return;
                int orig = (Integer) resObj;
                int defVal = (Integer) param.args[1];
                if (orig == defVal) return;

                int mapped = remapColor(orig, true);
                if (mapped != orig) param.setResult(mapped);
            }
        });
    }

    // -------------------------------------------------------------------------
    // Layer 1b: Stateful ColorStateList & TextView
    // -------------------------------------------------------------------------
    private static void hookColorStateLists() {
        XC_MethodHook cslHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                Object resObj = param.getResult();
                if (!(resObj instanceof Integer)) return;
                int orig = (Integer) resObj;
                int mapped = remapColor(orig, true);
                if (mapped != orig) param.setResult(mapped);
            }
        };

        safeHookMethod(ColorStateList.class, "getColorForState", int[].class, int.class, cslHook);
        safeHookMethod(ColorStateList.class, "getDefaultColor", cslHook);

        safeHookMethod(TextView.class, "setTextColor", int.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                int orig = (Integer) param.args[0];
                int mapped = remapColor(orig, false);
                if (mapped != orig) param.args[0] = mapped;
            }
        });
    }

    // -------------------------------------------------------------------------
    // Layer 2: Activity Window, PhoneWindow Bars & View Backgrounds
    // -------------------------------------------------------------------------
    private static void hookWindowAndViews() {
        safeHookMethod(Activity.class, "onCreate", Bundle.class, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Activity act = (Activity) param.thisObject;
                syncNightModeFromSystem(act);
                if (!sNightMode || act == null) return;
                Window w = act.getWindow();
                if (w != null) {
                    w.setBackgroundDrawable(new ColorDrawable(OLED_BLACK));
                    w.setStatusBarColor(OLED_BLACK);
                    w.setNavigationBarColor(OLED_BLACK);
                }
            }
        });

        Class<?> phoneWindowCls = XposedHelpers.findClassIfExists("com.android.internal.policy.PhoneWindow", null);
        if (phoneWindowCls != null) {
            XC_MethodHook barColorHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!sNightMode) return;
                    int orig = (Integer) param.args[0];
                    int mapped = remapColor(orig, true);
                    if (mapped != orig) param.args[0] = mapped;
                }
            };
            safeHookMethod(phoneWindowCls, "setStatusBarColor", int.class, barColorHook);
            safeHookMethod(phoneWindowCls, "setNavigationBarColor", int.class, barColorHook);
        }

        safeHookMethod(View.class, "setBackgroundColor", int.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                int orig = (Integer) param.args[0];
                int mapped = remapColor(orig, true);
                if (mapped != orig) param.args[0] = mapped;
            }
        });
    }

    // -------------------------------------------------------------------------
    // Layer 3: Drawables & Accent ColorFilters
    // -------------------------------------------------------------------------
    private static void hookDrawablesAndFilters() {
        XC_MethodHook drawableColorHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                int orig = (Integer) param.args[0];
                int mapped = remapColor(orig, true);
                if (mapped != orig) param.args[0] = mapped;
            }
        };

        safeHookCtor(ColorDrawable.class, int.class, drawableColorHook);
        safeHookMethod(ColorDrawable.class, "setColor", int.class, drawableColorHook);
        safeHookMethod(GradientDrawable.class, "setColor", int.class, drawableColorHook);
        safeHookMethod(GradientDrawable.class, "setColor", ColorStateList.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                ColorStateList csl = (ColorStateList) param.args[0];
                if (csl == null || csl.isStateful()) return;
                int orig = csl.getDefaultColor();
                int mapped = remapColor(orig, true);
                if (mapped != orig) param.args[0] = ColorStateList.valueOf(mapped);
            }
        });

        XC_MethodHook accentOnlyHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                int orig = (Integer) param.args[0];
                int mapped = remapColor(orig, false);
                if (mapped != orig) param.args[0] = mapped;
            }
        };

        safeHookMethod(Drawable.class, "setTint", int.class, accentOnlyHook);
        safeHookCtor(PorterDuffColorFilter.class, int.class, PorterDuff.Mode.class, accentOnlyHook);
        safeHookCtor(BlendModeColorFilter.class, int.class, BlendMode.class, accentOnlyHook);
    }

    // -------------------------------------------------------------------------
    // Layer 4: Jetpack Compose & Canvas Hot Path
    // -------------------------------------------------------------------------
    private static void hookPaintAndCanvas() {
        safeHookMethod(Paint.class, "setColor", int.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                int orig = (Integer) param.args[0];
                int mapped = remapColor(orig, true);
                if (mapped != orig) param.args[0] = mapped;
            }
        });

        safeHookMethod(Paint.class, "setColor", long.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                long origLong = (Long) param.args[0];
                if (!Color.isSrgb(origLong)) return;
                int orig = Color.toArgb(origLong);
                int mapped = remapColor(orig, true);
                if (mapped != orig) param.args[0] = Color.pack(mapped);
            }
        });

        XC_MethodHook canvasIntHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                int orig = (Integer) param.args[0];
                int mapped = remapColor(orig, true);
                if (mapped != orig) param.args[0] = mapped;
            }
        };

        XC_MethodHook canvasLongHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                long origLong = (Long) param.args[0];
                if (!Color.isSrgb(origLong)) return;
                int orig = Color.toArgb(origLong);
                int mapped = remapColor(orig, true);
                if (mapped != orig) param.args[0] = Color.pack(mapped);
            }
        };

        safeHookMethod(Canvas.class, "drawColor", int.class, canvasIntHook);
        safeHookMethod(Canvas.class, "drawColor", int.class, PorterDuff.Mode.class, canvasIntHook);
        safeHookMethod(Canvas.class, "drawColor", int.class, BlendMode.class, canvasIntHook);
        safeHookMethod(Canvas.class, "drawColor", long.class, canvasLongHook);
        safeHookMethod(Canvas.class, "drawColor", long.class, BlendMode.class, canvasLongHook);

        safeHookMethod(Canvas.class, "drawRGB", int.class, int.class, int.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                int orig = Color.rgb((Integer) param.args[0], (Integer) param.args[1], (Integer) param.args[2]);
                int mapped = remapColor(orig, true);
                if (mapped != orig) {
                    param.args[0] = Color.red(mapped);
                    param.args[1] = Color.green(mapped);
                    param.args[2] = Color.blue(mapped);
                }
            }
        });

        safeHookMethod(Canvas.class, "drawARGB", int.class, int.class, int.class, int.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                int orig = Color.argb((Integer) param.args[0], (Integer) param.args[1], (Integer) param.args[2], (Integer) param.args[3]);
                int mapped = remapColor(orig, true);
                if (mapped != orig) {
                    param.args[1] = Color.red(mapped);
                    param.args[2] = Color.green(mapped);
                    param.args[3] = Color.blue(mapped);
                }
            }
        });
    }

    // -------------------------------------------------------------------------
    // Layer 5: Google Search WebView SERP (Bypass glqy Override + V8 Verify)
    // -------------------------------------------------------------------------
    private static void hookMethodIfDeclared(Class<?> cls, String name, Class<?>[] params, XC_MethodHook hook) {
        try {
            Method m = cls.getDeclaredMethod(name, params);
            XposedBridge.hookMethod(m, hook);
        } catch (Throwable ignored) {}
    }

    private static void hookWebViewClientHierarchy(Class<?> startCls) {
        if (startCls == null || sClientInjectHook == null) return;
        for (Class<?> c = startCls; c != null && c != Object.class; c = c.getSuperclass()) {
            if (!WebViewClient.class.isAssignableFrom(c)) break;
            if (!sHookedWebClients.add(c)) continue;
            hookMethodIfDeclared(c, "onPageStarted", new Class<?>[]{WebView.class, String.class, Bitmap.class}, sClientInjectHook);
            hookMethodIfDeclared(c, "onPageCommitVisible", new Class<?>[]{WebView.class, String.class}, sClientInjectHook);
            hookMethodIfDeclared(c, "onPageFinished", new Class<?>[]{WebView.class, String.class}, sClientInjectHook);
        }
    }

    private static void hookWebChromeClientHierarchy(Class<?> startCls) {
        if (startCls == null || sChromeProgressHook == null) return;
        for (Class<?> c = startCls; c != null && c != Object.class; c = c.getSuperclass()) {
            if (!WebChromeClient.class.isAssignableFrom(c)) break;
            if (!sHookedChromeClients.add(c)) continue;
            hookMethodIfDeclared(c, "onProgressChanged", new Class<?>[]{WebView.class, int.class}, sChromeProgressHook);
        }
    }

    private static void attachLiveWebViewClients(WebView wv) {
        if (wv == null) return;
        try {
            WebViewClient wvc = wv.getWebViewClient();
            if (wvc != null) hookWebViewClientHierarchy(wvc.getClass());
        } catch (Throwable ignored) {}
        try {
            WebChromeClient wcc = wv.getWebChromeClient();
            if (wcc != null) hookWebChromeClientHierarchy(wcc.getClass());
        } catch (Throwable ignored) {}
    }

    private static boolean shouldThrottleInject(WebView wv, long minGapMs) {
        long now = SystemClock.uptimeMillis();
        synchronized (sLastInjectMs) {
            Long prev = sLastInjectMs.get(wv);
            if (prev != null && (now - prev) < minGapMs) {
                return true;
            }
            sLastInjectMs.put(wv, now);
            return false;
        }
    }

    private static void logErrOnce(String where, Throwable t) {
        if (sLoggedErr.compareAndSet(false, true)) {
            XposedBridge.log(TAG + "ERR " + where + ": " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static boolean evalJsBypassingSubclass(WebView wv, String js) {
        ValueCallback<String> cb = res -> {
            if (res != null && sLoggedJsRes.compareAndSet(false, true)) {
                XposedBridge.log(TAG + "SERP JS -> " + res);
            }
        };

        // Path 1: Invoke WebView.evaluateJavascript directly (bypasses any glqy override & our hook)
        if (sWebViewEvalJsMethod != null) {
            try {
                XposedBridge.invokeOriginalMethod(sWebViewEvalJsMethod, wv, new Object[]{js, cb});
                return true;
            } catch (Throwable t1) {
                logErrOnce("invokeOrig(evalJs)", t1);
            }
        }

        // Path 2: Standard virtual call with non-null ValueCallback
        sInOurEvalJs.set(Boolean.TRUE);
        try {
            wv.evaluateJavascript(js, cb);
            return true;
        } catch (Throwable t2) {
            logErrOnce("wv.evalJs", t2);
        } finally {
            sInOurEvalJs.remove();
        }

        // Path 3: Legacy javascript: URI fallback
        try {
            wv.loadUrl("javascript:" + js);
            return true;
        } catch (Throwable t3) {
            logErrOnce("wv.loadUrl(js)", t3);
            return false;
        }
    }

    private static void injectSerp(final WebView wv, final String hintUrl, final String via, final long minGapMs) {
        if (wv == null || !sNightMode) return;
        try {
            String url = (hintUrl != null && !hintUrl.isEmpty()) ? hintUrl : wv.getUrl();
            if (sLoggedWebView.compareAndSet(false, true)) {
                XposedBridge.log(TAG + "WebView seen (" + wv.getClass().getName() + ") via=" + via + " url=" + shortUrl(url));
            }
            if (!isGoogleSerpUrl(url)) return;
            if (minGapMs > 0 && shouldThrottleInject(wv, minGapMs)) return;

            attachLiveWebViewClients(wv);
            try {
                wv.setBackgroundColor(OLED_BLACK);
            } catch (Throwable t) {
                logErrOnce("wv.setBg", t);
            }

            if (evalJsBypassingSubclass(wv, buildSearchOledJs())) {
                if (sLoggedSerp.compareAndSet(false, true)) {
                    XposedBridge.log(TAG + "SERP injected via=" + via + " url=" + shortUrl(url));
                }
            }
        } catch (Throwable t) {
            logErrOnce("injectSerp(" + via + ")", t);
        }
    }

    private static void scheduleSerpInject(final WebView wv, final String hintUrl, final String via) {
        if (wv == null || !sNightMode) return;
        if (hintUrl != null && !hintUrl.isEmpty() && !isGoogleSerpUrl(hintUrl)) return;
        try {
            try {
                wv.setBackgroundColor(OLED_BLACK);
            } catch (Throwable ignored) {}
            wv.post(() -> injectSerp(wv, hintUrl, via, 0L));
            wv.postDelayed(() -> injectSerp(wv, hintUrl, via + "+350", 0L), 350L);
            wv.postDelayed(() -> injectSerp(wv, hintUrl, via + "+1200", 0L), 1200L);
        } catch (Throwable ignored) {}
    }

    private static void scanViewTreeForWebViews(View root, String via) {
        if (root == null) return;
        if (root instanceof WebView) {
            scheduleSerpInject((WebView) root, null, via);
            return;
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            int n = vg.getChildCount();
            for (int i = 0; i < n; i++) {
                scanViewTreeForWebViews(vg.getChildAt(i), via);
            }
        }
    }

    private static void hookSearchWebView() {
        sClientInjectHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                if (p.args != null && p.args.length >= 2 && p.args[0] instanceof WebView) {
                    WebView wv = (WebView) p.args[0];
                    String url = (p.args[1] instanceof String) ? (String) p.args[1] : null;
                    injectSerp(wv, url, "client", 0L);
                    scheduleSerpInject(wv, url, "client_post");
                }
            }
        };

        sChromeProgressHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                if (p.args != null && p.args.length >= 2 && p.args[0] instanceof WebView) {
                    int prog = (Integer) p.args[1];
                    if (prog >= 45) {
                        injectSerp((WebView) p.args[0], null, "progress", 350L);
                    }
                }
            }
        };

        hookWebViewClientHierarchy(WebViewClient.class);
        hookWebChromeClientHierarchy(WebChromeClient.class);

        try {
            XposedBridge.hookAllConstructors(WebView.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!sNightMode || !(param.thisObject instanceof WebView)) return;
                    try {
                        ((WebView) param.thisObject).setBackgroundColor(OLED_BLACK);
                    } catch (Throwable ignored) {}
                }
            });
            sHooksOk.incrementAndGet();
        } catch (Throwable t) {
            sHooksFail.incrementAndGet();
            XposedBridge.log(TAG + "WARN WebView ctor hook failed: " + t.getClass().getSimpleName());
        }

        safeHookMethod(View.class, "onAttachedToWindow", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (param.thisObject instanceof WebView) {
                    scheduleSerpInject((WebView) param.thisObject, null, "attach");
                }
            }
        });

        safeHookMethod(Activity.class, "onWindowFocusChanged", boolean.class, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!sNightMode || !Boolean.TRUE.equals(param.args[0])) return;
                Activity act = (Activity) param.thisObject;
                if (act != null && act.getWindow() != null) {
                    scanViewTreeForWebViews(act.getWindow().getDecorView(), "focus");
                }
            }
        });

        safeHookMethod(WebView.class, "setWebViewClient", WebViewClient.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                WebViewClient client = (WebViewClient) param.args[0];
                if (client != null) {
                    hookWebViewClientHierarchy(client.getClass());
                }
            }
        });

        safeHookMethod(WebView.class, "setWebChromeClient", WebChromeClient.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                WebChromeClient client = (WebChromeClient) param.args[0];
                if (client != null) {
                    hookWebChromeClientHierarchy(client.getClass());
                }
            }
        });

        XC_MethodHook loadHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!(param.thisObject instanceof WebView)) return;
                String url = (param.args != null && param.args.length > 0 && param.args[0] instanceof String)
                        ? (String) param.args[0] : null;
                if (url != null && url.startsWith("javascript:")) return;
                scheduleSerpInject((WebView) param.thisObject, url, "load");
            }
        };

        safeHookAllMethods(WebView.class, "loadUrl", loadHook);
        safeHookAllMethods(WebView.class, "loadData", loadHook);
        safeHookAllMethods(WebView.class, "loadDataWithBaseURL", loadHook);
        safeHookAllMethods(WebView.class, "postUrl", loadHook);
        safeHookAllMethods(WebView.class, "reload", loadHook);

        // Hook WebView.evaluateJavascript directly AND store the Method for invokeOriginalMethod
        try {
            sWebViewEvalJsMethod = WebView.class.getDeclaredMethod("evaluateJavascript", String.class, ValueCallback.class);
            XposedBridge.hookMethod(sWebViewEvalJsMethod, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (Boolean.TRUE.equals(sInOurEvalJs.get())) return;
                    if (param.thisObject instanceof WebView) {
                        injectSerp((WebView) param.thisObject, null, "evaljs", 1200L);
                    }
                }
            });
            sHooksOk.incrementAndGet();
        } catch (Throwable t) {
            sHooksFail.incrementAndGet();
            XposedBridge.log(TAG + "WARN WebView.evaluateJavascript hook failed: " + t.getClass().getSimpleName());
        }
    }

    private static String shortUrl(String url) {
        if (url == null) return "null";
        return url.length() > 64 ? url.substring(0, 64) : url;
    }

    private static boolean isGoogleSerpUrl(String url) {
        if (url == null || url.isEmpty() || url.startsWith("about:") || url.startsWith("data:") || url.startsWith("file:")) {
            return true;
        }
        String u = url.toLowerCase();
        int scheme = u.indexOf("://");
        if (scheme < 0) return true;
        int hostStart = scheme + 3;
        int hostEnd = u.indexOf('/', hostStart);
        String host = (hostEnd < 0) ? u.substring(hostStart) : u.substring(hostStart, hostEnd);
        return host.equals("google.com")
                || host.endsWith(".google.com")
                || host.startsWith("www.google.")
                || host.startsWith("google.")
                || host.contains(".google.");
    }

    private static String hexRgb(int color) {
        return String.format("#%06X", color & 0x00FFFFFF);
    }

    private static String buildSearchOledJs() {
        String accLight  = hexRgb(sAccentLight);
        String accMid    = hexRgb(sAccentMid);
        String accBorder = hexRgb(sAccentBoxBorder);
        String accCont   = hexRgb(sAccentContainer);

        return "(function(){try{"
                + "var css='"
                + ":root{--COEmY:#000!important;--xhUGwc:#000!important;--m3c1:#000!important;--m3c2:#0a0a0a!important;"
                + "--m3c6:#0c0c0c!important;--m3c7:#101010!important;--m3c11:#eaeaea!important;--m3c15:" + accLight + "!important;"
                + "--m3c17:" + accBorder + "!important;--YLNNHc:#eaeaea!important;--IXoxUe:#9e9e9e!important;"
                + "--TMYS9:" + accLight + "!important;--JKqx2:" + accLight + "!important;--bbQxAb:#c6c6c6!important;--gS5jXb:#262626!important;}"
                + "html,body,#main,#cnt,#rcnt,#center_col,#search,#rso,#top_nav,#appbar,.srp,.sfbg,header,footer,"
                + "[role=\"banner\"],[role=\"navigation\"],[role=\"main\"],[role=\"tablist\"],#hdtb,#hdtb-msb,#extabar{"
                + "background:#000!important;background-color:#000!important;}"
                // Accented OLED result cards, news cards & featured boxes
                + ".g,.MjjYud>.Ww4FFb,.mnr-c,.xpd,.kp-wholepage,.ULSxyf,g-card,g-inner-card,[data-sokoban-container]{"
                + "background:#090909!important;background-color:#090909!important;"
                + "border:1px solid " + accBorder + "!important;border-radius:14px!important;}"
                // Accented search bar, query chips & Show more button
                + "form[role=\"search\"]>div,textarea[name=\"q\"],input[name=\"q\"],.RNNXgb,.A8SBwf{"
                + "background:#0e0e0e!important;border:1px solid " + accBorder + "!important;}"
                + "g-scrolling-carousel a,g-scrolling-carousel [role=\"button\"],[role=\"listitem\"]>a,"
                + ".qR29te,.K8tyEc,.s75CSd{background-color:#0c0c0c!important;border:1px solid " + accBorder + "!important;border-radius:12px!important;}"
                // Monochrome ColorBlendr links, active tabs & AI Overview citation highlights
                + "a,a h3,[role=\"link\"],.LC20lb,.MBeuO,.oewGkc{color:" + accLight + "!important;}"
                + "a:visited,a:visited h3{color:" + accMid + "!important;}"
                + "mark,span[style*=\"background\"]{background-color:" + accCont + "!important;color:#fff!important;}"
                + "[aria-selected=\"true\"],[aria-current=\"page\"]{color:#fff!important;border-color:" + accLight + "!important;}"
                + "hr,[role=\"separator\"]{border-color:#222!important;background:#000!important;}"
                + "';"
                + "var mode='none';"
                // Primary CSP-safe path: adoptedStyleSheets bypasses style-src nonce checks
                + "try{if(document.adoptedStyleSheets!==undefined){"
                + "var sh=window.__gOledSheet;if(!sh){sh=new CSSStyleSheet();window.__gOledSheet=sh;}"
                + "sh.replaceSync(css);"
                + "var arr=Array.prototype.slice.call(document.adoptedStyleSheets);"
                + "if(arr.indexOf(sh)<0){arr.push(sh);document.adoptedStyleSheets=arr;}"
                + "mode='adopted';"
                + "}}catch(e){}"
                // Fallback <style> tag
                + "try{var st=document.getElementById('g-oled-mono');"
                + "if(!st){st=document.createElement('style');st.id='g-oled-mono';}"
                + "st.textContent=css;(document.head||document.documentElement).appendChild(st);"
                + "if(mode==='none')mode='style';"
                + "}catch(e){}"
                // Idempotent two-phase Read-Then-Write rAF sweep (handles Shadow DOM + rounded accented boxes)
                + "if(!window.__gOledRun){"
                + "var q=new Set(),raf=0;"
                + "function parseRgb(s){var m=/rgba?\\((\\d+),\\s*(\\d+),\\s*(\\d+)(?:,\\s*([\\d.]+))?\\)/.exec(s);"
                + "return m?[+m[1],+m[2],+m[3],m[4]===undefined?1:+m[4]]:null;}"
                + "function flush(){raf=0;var nodes=Array.from(q);q.clear();var bgW=[],bdW=[],fgW=[];"
                + "for(var i=0;i<nodes.length;i++){var el=nodes[i];if(!el||!el.isConnected)continue;"
                + "var tag=el.tagName;if(tag==='IMG'||tag==='VIDEO'||tag==='SVG'||tag==='CANVAS'||tag==='PATH'||tag==='PICTURE')continue;"
                + "var cs=getComputedStyle(el);"
                + "var br=parseFloat(cs.borderTopLeftRadius)||0;"
                + "var bg=parseRgb(cs.backgroundColor);"
                + "if(bg&&bg[3]>0.4){var mx=Math.max(bg[0],bg[1],bg[2]),mn=Math.min(bg[0],bg[1],bg[2]);"
                + "if(mx-mn<=18&&mx>0&&mx<=44){"
                + "if(br>=8&&el.offsetWidth>40&&el.offsetWidth<window.innerWidth-16){bgW.push([el,'#0a0a0a']);bdW.push([el,'1px solid " + accBorder + "']);}"
                + "else{bgW.push([el,'#000']);}}"
                + "else if(mx-mn<=18&&mx>44&&mx<=70){bgW.push([el,'#0f0f0f']);bdW.push([el,'1px solid " + accBorder + "']);}"
                + "else if(bg[2]>bg[1]&&bg[1]>=bg[0]&&(bg[2]-bg[0])>=20){bgW.push([el,'" + accCont + "']);}}"
                + "var bdc=parseRgb(cs.borderTopColor);"
                + "if(bdc&&bdc[3]>0.3&&parseFloat(cs.borderTopWidth)>0){var bmx=Math.max(bdc[0],bdc[1],bdc[2]),bmn=Math.min(bdc[0],bdc[1],bdc[2]);"
                + "if(bmx-bmn<=18&&bmx>=35&&bmx<=110){bdW.push([el,'1px solid " + accBorder + "']);}}"
                + "var fg=parseRgb(cs.color);"
                + "if(fg&&fg[3]>0.5&&fg[2]>fg[1]&&fg[1]>=fg[0]&&(fg[2]-fg[0])>=24&&(fg[2]-fg[1])*4>=(fg[2]-fg[0])){"
                + "fgW.push([el,'" + accLight + "']);}}"
                + "for(var j=0;j<bgW.length;j++){bgW[j][0].style.setProperty('background-color',bgW[j][1],'important');}"
                + "for(var k=0;k<bdW.length;k++){bdW[k][0].style.setProperty('border',bdW[k][1],'important');}"
                + "for(var m=0;m<fgW.length;m++){fgW[m][0].style.setProperty('color',fgW[m][1],'important');}}"
                + "window.__gOledRun=function(root){if(!root||root.nodeType!==1)return;q.add(root);"
                + "var ch=root.querySelectorAll('div,section,article,header,nav,aside,a,span,h3,button,g-card,mark');"
                + "for(var i=0;i<ch.length&&i<500;i++){var c=ch[i];q.add(c);if(c.shadowRoot)window.__gOledRun(c.shadowRoot);}"
                + "if(!raf)raf=requestAnimationFrame(flush);};"
                + "new MutationObserver(function(ms){for(var i=0;i<ms.length;i++){var ad=ms[i].addedNodes;"
                + "for(var j=0;j<ad.length;j++)if(ad[j].nodeType===1)window.__gOledRun(ad[j]);}})"
                + ".observe(document.documentElement,{childList:true,subtree:true});"
                + "}"
                + "window.__gOledRun(document.body||document.documentElement);"
                + "return 'ok:'+mode+':els='+(document.body?document.body.getElementsByTagName('*').length:0);"
                + "}catch(e){return 'err:'+e;}})();";
    }
}
