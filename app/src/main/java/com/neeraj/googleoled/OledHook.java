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
import android.view.ViewParent;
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

    private static final String PKG_SEARCH     = "com.google.android.googlequicksearchbox";
    private static final String PKG_PLAY       = "com.android.vending";
    private static final String PKG_MESSAGES   = "com.google.android.apps.messaging";
    private static final String PKG_TV         = "com.google.android.videos";
    private static final String PKG_PLAY_GAMES = "com.google.android.play.games";

    private static final int OLED_BLACK       = 0xFF000000;
    private static final int ELEVATED_CARD    = 0xFF121212;
    private static final int ELEVATED_SEARCH  = 0xFF141414;
    private static final int OUTLINE_MONO     = 0xFF2E2E2E;
    private static final int ON_ACCENT_DARK   = 0xFF0A0A0A;

    private static final int CACHE_VALUE_REMAP = 0x00000001;
    private static final int CACHE_KEEP_ORIG   = 0x00000002;

    private static final int[][] COMMON_STATES = new int[][]{
            new int[]{-android.R.attr.state_enabled},
            new int[]{android.R.attr.state_checked},
            new int[]{android.R.attr.state_selected},
            new int[]{android.R.attr.state_activated},
            new int[]{android.R.attr.state_pressed},
            new int[]{android.R.attr.state_focused},
            new int[]{}
    };

    // Live ColorBlendr monochrome accent ramp (read once before hooks attach)
    private static volatile int sAccentLight     = 0xFFD4D4D4; // system_accent1_200
    private static volatile int sAccentMid       = 0xFFA8A8A8; // system_accent1_300
    private static volatile int sAccentBoxBorder = 0xFF3A3A3A; // subtle SERP card border
    private static volatile int sAccentContainer = 0xFF2E2E2E; // system_accent1_700

    private static volatile boolean sNightMode   = true;
    private static volatile boolean sIsSearchApp = false;
    private static volatile boolean sIsPlayGames = false;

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
        sIsPlayGames = PKG_PLAY_GAMES.equals(pkg);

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

        XposedBridge.log(TAG + "v1.7 active in " + proc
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
        if (PKG_PLAY_GAMES.equals(pkg)) {
            return proc.equals(PKG_PLAY_GAMES);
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
            int rawBorder    = toMonochrome(sys.getColor(android.R.color.system_accent1_600, null), 0xFF3A3A3A);
            int by = rawBorder & 0xFF;
            if (by < 0x32) by = 0x34;
            else if (by > 0x42) by = 0x3E;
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

        // 1. Dark near-neutral surfaces -> OLED #000000 canvas + distinct elevated cards
        if (remapDarkSurfaces && delta <= 16 && max <= 74) {
            int out = color;
            if (sIsPlayGames) {
                // Play Games inverts card/canvas brightness: hero cards sit at ~#121212 while canvas/nav sit at #202124
                if (max <= 14) out = alpha;
                else if (max <= 24) out = alpha | (ELEVATED_CARD & 0x00FFFFFF);
                else if (max <= 44) out = alpha;
                else out = alpha | (ELEVATED_SEARCH & 0x00FFFFFF);
            } else if (sIsSearchApp) {
                if (max <= 38) out = alpha;
                else out = alpha | (ELEVATED_SEARCH & 0x00FFFFFF);
            } else {
                if (max <= 25) out = alpha;
                else if (max <= 54) out = alpha | (ELEVATED_CARD & 0x00FFFFFF);
            }
            if (out != color && sLoggedRemap.compareAndSet(false, true)) {
                XposedBridge.log(TAG + "native remap active (" + hexRgb(color) + " -> " + hexRgb(out) + ")");
            }
            return out;
        }

        // 2. Google UI blues (188..245 deg) -> live ColorBlendr monochrome ramp
        if (delta >= 18 && b > g && g >= r && ((b - g) * 6 >= (b - r))) {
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

        // 3. Play Games brand greens/teals (#34A853, #5BB974, #81C995, #00A878, #01875F) -> ColorBlendr monochrome
        if (sIsPlayGames && delta >= 20 && g > r && g >= b && ((g - r) * 3 >= delta)) {
            final int y = (299 * r + 587 * g + 114 * b) / 1000;
            final int monoRgb;
            if (y >= 115) {
                monoRgb = sAccentLight & 0x00FFFFFF;
            } else if (y >= 72) {
                monoRgb = sAccentMid & 0x00FFFFFF;
            } else if (y >= 36) {
                monoRgb = sAccentContainer & 0x00FFFFFF;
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

    private static ColorStateList remapColorStateList(ColorStateList csl, boolean remapDarkSurfaces) {
        if (csl == null) return null;
        if (!csl.isStateful()) {
            int orig = csl.getDefaultColor();
            int mapped = remapColor(orig, remapDarkSurfaces);
            return (mapped != orig) ? ColorStateList.valueOf(mapped) : csl;
        }

        int defOrig = csl.getDefaultColor();
        int[] outColors = new int[COMMON_STATES.length];
        boolean changed = false;
        for (int i = 0; i < COMMON_STATES.length; i++) {
            int orig = csl.getColorForState(COMMON_STATES[i], defOrig);
            int mapped = remapColor(orig, remapDarkSurfaces);
            outColors[i] = mapped;
            if (mapped != orig) changed = true;
        }
        return changed ? new ColorStateList(COMMON_STATES, outColors) : csl;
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
        if (n.equals("games_badge_logo_green")) {
            return CACHE_KEEP_ORIG;
        }
        if (n.contains("error") || n.contains("yellow") || n.contains("red")
                || (!sIsPlayGames && n.contains("green"))) {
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
                || n.equals("games_destination_bg")
                || n.equals("games_client_ui_bg_gradient")
                || n.contains("surface_container_lowest")
                || (n.contains("dark") && n.contains("surface_container_low"))) {
            return OLED_BLACK;
        }

        if (n.equals("games__popup__background_dark")
                || n.equals("games__popup_background_dark")
                || n.equals("games__copy_box_background_dark")
                || n.equals("games_image_placeholder_dark")
                || n.equals("games__ghost_shimmer_dark")
                || n.equals("games__colorSurfaceHighlight")
                || n.equals("games__card_green_background")) {
            return ELEVATED_CARD;
        }

        if (n.contains("dark") && n.contains("surface_container_high")) {
            return sIsSearchApp ? ELEVATED_SEARCH : 0xFF161616;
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
                || n.equals("bugle_color_outline_variant")
                || n.equals("games__card_green_border")
                || n.equals("games__card_green_border_dark")
                || n.equals("games_metagame_avatar_outline")) {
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
        XC_MethodHook cslLookupHook = new XC_MethodHook() {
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

        safeHookMethod(ColorStateList.class, "getColorForState", int[].class, int.class, cslLookupHook);
        safeHookMethod(ColorStateList.class, "getDefaultColor", cslLookupHook);

        XC_MethodHook cslAccentReturnHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                Object res = param.getResult();
                if (!(res instanceof ColorStateList)) return;
                ColorStateList orig = (ColorStateList) res;
                ColorStateList mapped = remapColorStateList(orig, false);
                if (mapped != orig) param.setResult(mapped);
            }
        };
        safeHookMethod(Resources.class, "getColorStateList", int.class, Resources.Theme.class, cslAccentReturnHook);
        safeHookMethod(TypedArray.class, "getColorStateList", int.class, cslAccentReturnHook);

        safeHookMethod(TextView.class, "setTextColor", int.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                int orig = (Integer) param.args[0];
                int mapped = remapColor(orig, false);
                if (mapped != orig) param.args[0] = mapped;
            }
        });

        safeHookMethod(TextView.class, "setTextColor", ColorStateList.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                ColorStateList orig = (ColorStateList) param.args[0];
                ColorStateList mapped = remapColorStateList(orig, false);
                if (mapped != orig) param.args[0] = mapped;
            }
        });
    }

    // -------------------------------------------------------------------------
    // Layer 2: Activity Window, PhoneWindow Bars & View Backgrounds/Tints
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

        safeHookMethod(View.class, "setBackgroundTintList", ColorStateList.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                ColorStateList orig = (ColorStateList) param.args[0];
                ColorStateList mapped = remapColorStateList(orig, true);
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
                ColorStateList orig = (ColorStateList) param.args[0];
                ColorStateList mapped = remapColorStateList(orig, true);
                if (mapped != orig) param.args[0] = mapped;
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
        safeHookMethod(Drawable.class, "setTintList", ColorStateList.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!sNightMode) return;
                ColorStateList orig = (ColorStateList) param.args[0];
                ColorStateList mapped = remapColorStateList(orig, false);
                if (mapped != orig) param.args[0] = mapped;
            }
        });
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
    // Layer 5: Google Search WebView SERP (Single Clean Box Per Section)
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

    private static void darkenWebViewBacking(WebView wv) {
        if (wv == null) return;
        try {
            if (wv.getClass() == WebView.class) {
                wv.setBackgroundColor(OLED_BLACK);
            } else {
                ViewParent p = wv.getParent();
                if (p instanceof View) {
                    ((View) p).setBackgroundColor(OLED_BLACK);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static boolean evalJsBypassingSubclass(WebView wv, String js) {
        ValueCallback<String> cb = res -> {
            if (res != null && !res.contains("els=0") && sLoggedJsRes.compareAndSet(false, true)) {
                XposedBridge.log(TAG + "SERP JS -> " + res);
            }
        };

        if (sWebViewEvalJsMethod != null) {
            try {
                XposedBridge.invokeOriginalMethod(sWebViewEvalJsMethod, wv, new Object[]{js, cb});
                return true;
            } catch (Throwable t1) {
                logErrOnce("invokeOrig(evalJs)", t1);
            }
        }

        sInOurEvalJs.set(Boolean.TRUE);
        try {
            wv.evaluateJavascript(js, cb);
            return true;
        } catch (Throwable t2) {
            logErrOnce("wv.evalJs", t2);
        } finally {
            sInOurEvalJs.remove();
        }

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
            darkenWebViewBacking(wv);

            if (evalJsBypassingSubclass(wv, buildSearchOledJs())) {
                if (url != null && url.contains("/search") && sLoggedSerp.compareAndSet(false, true)) {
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
            darkenWebViewBacking(wv);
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
                + "--m3c6:#0e0e0e!important;--m3c7:#141414!important;--m3c11:#eaeaea!important;--m3c15:" + accLight + "!important;"
                + "--m3c17:" + accBorder + "!important;--YLNNHc:#eaeaea!important;--IXoxUe:#9e9e9e!important;"
                + "--TMYS9:" + accLight + "!important;--JKqx2:" + accLight + "!important;--bbQxAb:#c6c6c6!important;--gS5jXb:#222!important;}"
                + "html,body,#main,#cnt,#rcnt,#center_col,#search,#rso,#top_nav,#appbar,.srp,.sfbg,header,footer,"
                + "[role=\"banner\"],[role=\"navigation\"],[role=\"main\"],[role=\"tablist\"],#hdtb,#hdtb-msb,#extabar{"
                + "background:#000!important;background-color:#000!important;}"
                + "[role=\"tablist\"] *,#hdtb *,#top_nav *{border-left-width:0!important;border-right-width:0!important;}"
                + "g-scrolling-carousel a[role=\"button\"],.qR29te,.K8tyEc,.s75CSd{"
                + "background-color:#0e0e0e!important;border:1px solid " + accBorder + "!important;border-radius:14px!important;}"
                + "[data-goled-card=\"1\"] g-card,[data-goled-card=\"1\"] g-inner-card{"
                + "background:#121212!important;background-color:#121212!important;"
                + "border:1px solid #282828!important;border-radius:14px!important;}"
                + "[data-goled-card=\"1\"]{"
                + "background:#0a0a0a!important;background-color:#0a0a0a!important;"
                + "border:1px solid " + accBorder + "!important;border-radius:16px!important;"
                + "margin:8px 6px!important;padding:10px 12px!important;box-sizing:border-box!important;overflow:hidden!important;}"
                + "mark,span[data-goled-hl=\"1\"]{"
                + "background-color:#262626!important;color:#fff!important;border:none!important;border-radius:4px!important;padding:0 3px!important;}"
                + "a,a h3,[role=\"link\"],.LC20lb,.MBeuO,.oewGkc{color:" + accLight + "!important;}"
                + "a:visited,a:visited h3{color:" + accMid + "!important;}"
                + "[aria-selected=\"true\"],[aria-current=\"page\"]{color:#fff!important;border-bottom-color:" + accLight + "!important;}"
                + "hr,[role=\"separator\"]{border-color:#1c1c1c!important;background:#000!important;}"
                + "';"
                + "var mode='none';"
                + "try{if(document.adoptedStyleSheets!==undefined){"
                + "var sh=window.__gOledSheet;if(!sh){sh=new CSSStyleSheet();window.__gOledSheet=sh;}"
                + "sh.replaceSync(css);"
                + "var arr=Array.prototype.slice.call(document.adoptedStyleSheets);"
                + "if(arr.indexOf(sh)<0){arr.push(sh);document.adoptedStyleSheets=arr;}"
                + "mode='adopted';"
                + "}}catch(e){}"
                + "try{var st=document.getElementById('g-oled-mono');"
                + "if(!st){st=document.createElement('style');st.id='g-oled-mono';}"
                + "st.textContent=css;(document.head||document.documentElement).appendChild(st);"
                + "if(mode==='none')mode='style';"
                + "}catch(e){}"
                + "if(!window.__gOledRun){"
                + "var q=new Set(),raf=0;"
                + "var SKIP_TAG={IMG:1,VIDEO:1,SVG:1,CANVAS:1,PATH:1,PICTURE:1,SCRIPT:1,STYLE:1};"
                + "function parseRgb(s){var m=/rgba?\\((\\d+),\\s*(\\d+),\\s*(\\d+)(?:,\\s*([\\d.]+))?\\)/.exec(s);"
                + "return m?[+m[1],+m[2],+m[3],m[4]===undefined?1:+m[4]]:null;}"
                + "function isBlue(c){return c&&c[3]>0.25&&c[2]>c[1]&&c[1]>=c[0]&&(c[2]-c[0])>=20&&(c[2]-c[1])*6>=(c[2]-c[0]);}"
                + "function tagCards(){"
                + "var cand=document.querySelectorAll('#rso>div,.MjjYud,.mnr-c,.xpd,.kp-wholepage,[data-sokoban-container]');"
                + "var toTag=[];"
                + "for(var i=0;i<cand.length;i++){var el=cand[i];"
                + "if(!el||!el.isConnected||el.hasAttribute('data-goled-card'))continue;"
                + "if(el.closest('[data-goled-card],#hdtb,#top_nav,header,footer,[role=\"tablist\"],form[role=\"search\"],g-scrolling-carousel'))continue;"
                + "if(el.querySelector('[data-goled-card]'))continue;"
                + "if(el.offsetHeight<56||el.offsetWidth<180)continue;"
                + "if(el.offsetHeight>window.innerHeight*2.6)continue;"
                + "if(!el.querySelector('a,h3,img,p,span'))continue;"
                + "var multi=el.querySelectorAll(':scope>.MjjYud,:scope>.mnr-c,:scope>.g,:scope>div>.MjjYud');"
                + "if(multi.length>=2)continue;"
                + "var nested=false;"
                + "for(var j=0;j<toTag.length;j++){if(toTag[j].contains(el)||el.contains(toTag[j])){nested=true;break;}}"
                + "if(!nested)toTag.push(el);}"
                + "for(var m=0;m<toTag.length;m++){toTag[m].setAttribute('data-goled-card','1');}"
                + "}"
                + "function flush(){raf=0;tagCards();var nodes=Array.from(q);q.clear();"
                + "var bgW=[],biW=[],bdColW=[],fgW=[],hlW=[];"
                + "for(var i=0;i<nodes.length;i++){var el=nodes[i];if(!el||!el.isConnected)continue;"
                + "var tag=el.tagName;if(SKIP_TAG[tag]||el.hasAttribute('data-goled-card'))continue;"
                + "var cs=getComputedStyle(el);"
                + "var isInline=(cs.display==='inline'||tag==='SPAN'||tag==='MARK');"
                + "var inCard=!!el.closest('[data-goled-card]');"
                + "var inNav=!!el.closest('[role=\"tablist\"],#hdtb,#top_nav,header');"
                + "var bg=parseRgb(cs.backgroundColor);"
                + "if(bg&&bg[3]>0.25){var mx=Math.max(bg[0],bg[1],bg[2]),mn=Math.min(bg[0],bg[1],bg[2]);"
                + "if(isInline&&isBlue(bg)){hlW.push(el);}"
                + "else if(!isInline&&mx-mn<=18&&mx>0&&mx<=44){bgW.push([el,inCard?'transparent':'#000']);}"
                + "else if(!isInline&&mx-mn<=18&&mx>44&&mx<=78){bgW.push([el,inNav?'#000':'#121212']);}"
                + "else if(!isInline&&isBlue(bg)){bgW.push([el,'" + accCont + "']);}}"
                + "if(!isInline){"
                + "var bi=cs.backgroundImage;"
                + "if(bi&&bi.indexOf('linear-gradient')>=0&&bi.indexOf('url(')<0){"
                + "if(/rgba?\\(\\s*(?:1[0-9]|2[0-9]|3[0-9]|4[0-9]|5[0-9]|6[0-9])\\s*,\\s*(?:1[0-9]|2[0-9]|3[0-9]|4[0-9]|5[0-9]|6[0-9])\\s*,\\s*(?:1[0-9]|2[0-9]|3[0-9]|4[0-9]|5[0-9]|6[0-9])/.test(bi)){"
                + "biW.push([el,inCard?'linear-gradient(180deg,rgba(10,10,10,0) 0%,#0a0a0a 88%)':'linear-gradient(180deg,rgba(0,0,0,0) 0%,#000 88%)']);}}}"
                + "if(!isInline&&!inNav){"
                + "var hasBd=(parseFloat(cs.borderTopWidth)>0||parseFloat(cs.borderBottomWidth)>0||parseFloat(cs.borderLeftWidth)>0||parseFloat(cs.borderRightWidth)>0);"
                + "if(hasBd){var bdc=parseRgb(cs.borderTopColor)||parseRgb(cs.borderBottomColor);"
                + "if(bdc&&bdc[3]>0.25){var bmx=Math.max(bdc[0],bdc[1],bdc[2]),bmn=Math.min(bdc[0],bdc[1],bdc[2]);"
                + "if((bmx-bmn<=18&&bmx>=35&&bmx<=120)||isBlue(bdc)){bdColW.push([el,'" + accBorder + "']);}}}}"
                + "var fg=parseRgb(cs.color);"
                + "if(isBlue(fg)){fgW.push([el,'" + accLight + "']);}}"
                + "for(var j=0;j<bgW.length;j++){bgW[j][0].style.setProperty('background-color',bgW[j][1],'important');}"
                + "for(var g=0;g<biW.length;g++){biW[g][0].style.setProperty('background-image',biW[g][1],'important');}"
                + "for(var k=0;k<bdColW.length;k++){bdColW[k][0].style.setProperty('border-color',bdColW[k][1],'important');}"
                + "for(var m=0;m<fgW.length;m++){fgW[m][0].style.setProperty('color',fgW[m][1],'important');}"
                + "for(var h=0;h<hlW.length;h++){hlW[h].setAttribute('data-goled-hl','1');}}"
                + "window.__gOledRun=function(root){if(!root||root.nodeType!==1)return;q.add(root);"
                + "var ch=root.querySelectorAll('div,section,article,header,nav,aside,a,span,h3,button,g-card,mark');"
                + "for(var i=0;i<ch.length&&i<550;i++){var c=ch[i];q.add(c);if(c.shadowRoot)window.__gOledRun(c.shadowRoot);}"
                + "if(!raf)raf=requestAnimationFrame(flush);};"
                + "new MutationObserver(function(ms){for(var i=0;i<ms.length;i++){var ad=ms[i].addedNodes;"
                + "for(var j=0;j<ad.length;j++)if(ad[j].nodeType===1)window.__gOledRun(ad[j]);}})"
                + ".observe(document.documentElement,{childList:true,subtree:true});"
                + "}"
                + "window.__gOledRun(document.body||document.documentElement);"
                + "return 'ok:'+mode+':els='+(document.body?document.body.getElementsByTagName('*').length:0)+':cards='+document.querySelectorAll('[data-goled-card]').length;"
                + "}catch(e){return 'err:'+e;}})();";
    }
}
