package com.neeraj.googleoled;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.content.res.TypedArray;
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
import android.view.View;
import android.view.Window;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public final class OledHook implements IXposedHookLoadPackage {

    private static final String PKG_SEARCH   = "com.google.android.googlequicksearchbox";
    private static final String PKG_PLAY     = "com.android.vending";
    private static final String PKG_MESSAGES = "com.google.android.apps.messaging";
    private static final String PKG_TV       = "com.google.android.videos";

    private static final int OLED_BLACK       = 0xFF000000;
    private static final int ELEVATED_CARD    = 0xFF121212;
    private static final int ELEVATED_SEARCH  = 0xFF141414;
    private static final int OUTLINE_MONO     = 0xFF262626;
    private static final int ON_ACCENT_DARK   = 0xFF0A0A0A;

    // Resource-name cache sentinels (0x00 alpha cannot collide with opaque overrides)
    private static final int CACHE_VALUE_REMAP = 0x00000001;
    private static final int CACHE_KEEP_ORIG   = 0x00000002;

    // Live ColorBlendr monochrome accent ramp (loaded before hooks attach)
    private static volatile int sAccentLight     = 0xFFD0D0D0; // system_accent1_200
    private static volatile int sAccentMid       = 0xFFA8A8A8; // system_accent1_300
    private static volatile int sAccentContainer = 0xFF2E2E2E; // system_accent1_700
    private static volatile int sAccentDarkCont  = 0xFF1A1A1A; // system_accent1_800

    private static volatile boolean sIsSearchApp = false;
    private static volatile boolean sIsMessages  = false;

    private static final ConcurrentHashMap<Integer, Integer> sResCache = new ConcurrentHashMap<>(512);
    private static final Set<Class<?>> sHookedWebClients =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        final String pkg = lpparam.packageName;
        final String proc = lpparam.processName != null ? lpparam.processName : pkg;

        if (!shouldHookProcess(pkg, proc)) {
            return;
        }

        sIsSearchApp = PKG_SEARCH.equals(pkg);
        sIsMessages = PKG_MESSAGES.equals(pkg);

        // Read live ColorBlendr monochrome accents BEFORE attaching Resources hooks
        loadColorBlendrMonochromeAccents();

        hookResourcesAndTheme();
        hookWindowAndViews();
        hookDrawablesAndFilters();
        hookPaintAndCanvas();

        if (sIsSearchApp) {
            hookSearchWebView();
        }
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

    private static boolean isNightMode() {
        try {
            Configuration cfg = Resources.getSystem().getConfiguration();
            return (cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable t) {
            return true;
        }
    }

    private static void loadColorBlendrMonochromeAccents() {
        try {
            Resources sys = Resources.getSystem();
            sAccentLight     = toMonochrome(sys.getColor(android.R.color.system_accent1_200, null), 0xFFD0D0D0);
            sAccentMid       = toMonochrome(sys.getColor(android.R.color.system_accent1_300, null), 0xFFA8A8A8);
            sAccentContainer = toMonochrome(sys.getColor(android.R.color.system_accent1_700, null), 0xFF2E2E2E);
            sAccentDarkCont  = toMonochrome(sys.getColor(android.R.color.system_accent1_800, null), 0xFF1A1A1A);
        } catch (Throwable ignored) {
            // Keep verified ColorBlendr monochrome fallbacks
        }
    }

    // Ensures even a slightly tinted Monet token stays cleanly neutral monochrome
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

    /**
     * Zero-allocation integer remapper (hot path for Compose Paint & Resources).
     * - Dark neutral surfaces -> #000000 (canvas) or #121212/#141414 (elevated cards/bubbles/pills)
     * - Google/Play/Messages UI blues (195..240 deg) -> live ColorBlendr monochrome ramp
     * - Green/Red/Yellow status badges, stars, and photos remain 100% untouched
     */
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

        // 1. Dark near-neutral surfaces (handles #121212, #131314, #1B1B1F, #1E1F20, #1F1F1F, #202124, #303134)
        if (remapDarkSurfaces && delta <= 16 && max <= 60) {
            if (sIsSearchApp) {
                if (max <= 38) {
                    return alpha; // Pure #000000 preserving alpha
                }
                if (max <= 58) {
                    return alpha | (ELEVATED_SEARCH & 0x00FFFFFF);
                }
            } else {
                // Play Store, Messages, Google TV: preserve distinct chat bubbles/chips above #000000
                if (max <= 25) {
                    return alpha;
                }
                if (max <= 48) {
                    return alpha | (ELEVATED_CARD & 0x00FFFFFF);
                }
            }
            return color;
        }

        // 2. Google UI Blue / Slate-Blue Accents (strictly 195..240 deg: b > g >= r and (b-g)/(b-r) >= 0.25)
        if (delta >= 18 && b > g && g >= r && ((b - g) * 4 >= (b - r))) {
            final int y = (299 * r + 587 * g + 114 * b) / 1000;
            final int monoRgb;
            if (y >= 150) {
                // Light blue buttons / active icons / links (#A8C7FA, #8AB4F8, #C2E7FF, #D3E3FD)
                monoRgb = sAccentLight & 0x00FFFFFF;
            } else if (y >= 95) {
                // Primary Google blue (#4285F4, #1A73E8, #0B57D0, #669DF6)
                monoRgb = sAccentMid & 0x00FFFFFF;
            } else if (y >= 40) {
                // Active nav pill / blue containers / RCS outgoing bubbles (#004A77, #0842A0, #394457)
                monoRgb = sAccentContainer & 0x00FFFFFF;
            } else if (y >= 24 && b < 90) {
                // Very dark blue-tinted surface (#1A2230, #1E2530) -> OLED black
                monoRgb = 0x000000;
            } else {
                // Deep navy on-primary text/icons (#062E6F, #041E49, #003355) -> crisp near-black
                monoRgb = ON_ACCENT_DARK & 0x00FFFFFF;
            }
            return alpha | monoRgb;
        }

        return color;
    }

    private static int resolveNamedResource(Resources res, int resId) {
        if (resId == 0) return CACHE_VALUE_REMAP;
        Integer cached = sResCache.get(resId);
        if (cached != null) return cached;

        int decision = CACHE_VALUE_REMAP;
        try {
            // Skip framework android:* IDs except surface/accent tokens already handled by ColorBlendr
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
        // Explicit preservation for semantic status/warning colors
        if (n.contains("error") || n.contains("yellow") || n.contains("green") || n.contains("red")) {
            return CACHE_KEEP_ORIG;
        }

        // GM3 / M3 dark canvases & surface tiers (confirmed in Search, TV, Messages Probe 2)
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

        // Monochrome primary / secondary / tertiary accents synced to ColorBlendr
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
                if (!isNightMode()) return;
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
                if (mapped != orig) {
                    param.setResult(mapped);
                }
            }
        };

        try {
            XposedHelpers.findAndHookMethod(Resources.class, "getColor", int.class, Resources.Theme.class, getColorHook);
            XposedHelpers.findAndHookMethod(Resources.class, "getColor", int.class, getColorHook);
        } catch (Throwable ignored) {}

        try {
            XposedHelpers.findAndHookMethod(TypedArray.class, "getColor", int.class, int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!isNightMode()) return;
                    Object resObj = param.getResult();
                    if (!(resObj instanceof Integer)) return;
                    int orig = (Integer) resObj;
                    int defVal = (Integer) param.args[1];
                    if (orig == defVal) return;

                    int mapped = remapColor(orig, true);
                    if (mapped != orig) {
                        param.setResult(mapped);
                    }
                }
            });
        } catch (Throwable ignored) {}
    }

    // -------------------------------------------------------------------------
    // Layer 2: Activity Window, Status/Nav Bars & View Backgrounds
    // -------------------------------------------------------------------------
    private static void hookWindowAndViews() {
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onCreate", Bundle.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!isNightMode()) return;
                    Activity act = (Activity) param.thisObject;
                    Window w = act.getWindow();
                    if (w != null) {
                        w.setBackgroundDrawable(new ColorDrawable(OLED_BLACK));
                        w.setStatusBarColor(OLED_BLACK);
                        w.setNavigationBarColor(OLED_BLACK);
                    }
                }
            });
        } catch (Throwable ignored) {}

        XC_MethodHook barColorHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!isNightMode()) return;
                int orig = (Integer) param.args[0];
                int mapped = remapColor(orig, true);
                if (mapped != orig) param.args[0] = mapped;
            }
        };

        try {
            XposedHelpers.findAndHookMethod(Window.class, "setStatusBarColor", int.class, barColorHook);
            XposedHelpers.findAndHookMethod(Window.class, "setNavigationBarColor", int.class, barColorHook);
        } catch (Throwable ignored) {}

        try {
            XposedHelpers.findAndHookMethod(View.class, "setBackgroundColor", int.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!isNightMode()) return;
                    int orig = (Integer) param.args[0];
                    int mapped = remapColor(orig, true);
                    if (mapped != orig) param.args[0] = mapped;
                }
            });
        } catch (Throwable ignored) {}
    }

    // -------------------------------------------------------------------------
    // Layer 3: Drawables & Accent ColorFilters
    // -------------------------------------------------------------------------
    private static void hookDrawablesAndFilters() {
        XC_MethodHook drawableColorHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!isNightMode()) return;
                int orig = (Integer) param.args[0];
                int mapped = remapColor(orig, true);
                if (mapped != orig) param.args[0] = mapped;
            }
        };

        try {
            XposedHelpers.findAndHookConstructor(ColorDrawable.class, int.class, drawableColorHook);
            XposedHelpers.findAndHookMethod(ColorDrawable.class, "setColor", int.class, drawableColorHook);
            XposedHelpers.findAndHookMethod(GradientDrawable.class, "setColor", int.class, drawableColorHook);
            XposedHelpers.findAndHookMethod(GradientDrawable.class, "setColor", ColorStateList.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!isNightMode()) return;
                    ColorStateList csl = (ColorStateList) param.args[0];
                    if (csl == null || csl.isStateful()) return;
                    int orig = csl.getDefaultColor();
                    int mapped = remapColor(orig, true);
                    if (mapped != orig) {
                        param.args[0] = ColorStateList.valueOf(mapped);
                    }
                }
            });
        } catch (Throwable ignored) {}

        // Monochrome vector icon tints (UI blues only; preserve dark/status icon tints)
        XC_MethodHook accentOnlyHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!isNightMode()) return;
                int orig = (Integer) param.args[0];
                int mapped = remapColor(orig, false);
                if (mapped != orig) param.args[0] = mapped;
            }
        };

        try {
            XposedHelpers.findAndHookMethod(Drawable.class, "setTint", int.class, accentOnlyHook);
            XposedHelpers.findAndHookConstructor(PorterDuffColorFilter.class, int.class, PorterDuff.Mode.class, accentOnlyHook);
            XposedHelpers.findAndHookConstructor(BlendModeColorFilter.class, int.class, BlendMode.class, accentOnlyHook);
        } catch (Throwable ignored) {}
    }

    // -------------------------------------------------------------------------
    // Layer 4: Jetpack Compose & Canvas Hot Path (Android 16 Wide-Gamut Safe)
    // -------------------------------------------------------------------------
    private static void hookPaintAndCanvas() {
        try {
            XposedHelpers.findAndHookMethod(Paint.class, "setColor", int.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!isNightMode()) return;
                    int orig = (Integer) param.args[0];
                    int mapped = remapColor(orig, true);
                    if (mapped != orig) param.args[0] = mapped;
                }
            });

            XposedHelpers.findAndHookMethod(Paint.class, "setColor", long.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!isNightMode()) return;
                    long origLong = (Long) param.args[0];
                    if (!Color.isSrgb(origLong)) return;
                    int orig = Color.toArgb(origLong);
                    int mapped = remapColor(orig, true);
                    if (mapped != orig) param.args[0] = Color.pack(mapped);
                }
            });
        } catch (Throwable ignored) {}

        XC_MethodHook canvasIntHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!isNightMode()) return;
                int orig = (Integer) param.args[0];
                int mapped = remapColor(orig, true);
                if (mapped != orig) param.args[0] = mapped;
            }
        };

        XC_MethodHook canvasLongHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!isNightMode()) return;
                long origLong = (Long) param.args[0];
                if (!Color.isSrgb(origLong)) return;
                int orig = Color.toArgb(origLong);
                int mapped = remapColor(orig, true);
                if (mapped != orig) param.args[0] = Color.pack(mapped);
            }
        };

        try {
            XposedHelpers.findAndHookMethod(Canvas.class, "drawColor", int.class, canvasIntHook);
            XposedHelpers.findAndHookMethod(Canvas.class, "drawColor", int.class, PorterDuff.Mode.class, canvasIntHook);
            XposedHelpers.findAndHookMethod(Canvas.class, "drawColor", int.class, BlendMode.class, canvasIntHook);
            XposedHelpers.findAndHookMethod(Canvas.class, "drawColor", long.class, canvasLongHook);
            XposedHelpers.findAndHookMethod(Canvas.class, "drawColor", long.class, BlendMode.class, canvasLongHook);

            XposedHelpers.findAndHookMethod(Canvas.class, "drawRGB", int.class, int.class, int.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!isNightMode()) return;
                    int r = (Integer) param.args[0];
                    int g = (Integer) param.args[1];
                    int b = (Integer) param.args[2];
                    int orig = Color.rgb(r, g, b);
                    int mapped = remapColor(orig, true);
                    if (mapped != orig) {
                        param.args[0] = Color.red(mapped);
                        param.args[1] = Color.green(mapped);
                        param.args[2] = Color.blue(mapped);
                    }
                }
            });

            XposedHelpers.findAndHookMethod(Canvas.class, "drawARGB", int.class, int.class, int.class, int.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!isNightMode()) return;
                    int a = (Integer) param.args[0];
                    int r = (Integer) param.args[1];
                    int g = (Integer) param.args[2];
                    int b = (Integer) param.args[3];
                    int orig = Color.argb(a, r, g, b);
                    int mapped = remapColor(orig, true);
                    if (mapped != orig) {
                        param.args[1] = Color.red(mapped);
                        param.args[2] = Color.green(mapped);
                        param.args[3] = Color.blue(mapped);
                    }
                }
            });
        } catch (Throwable ignored) {}
    }

    // -------------------------------------------------------------------------
    // Layer 5: Google Search WebView SERP (SignalOLED Read-Then-Write + Observer)
    // -------------------------------------------------------------------------
    private static void hookSearchWebView() {
        try {
            XposedBridge.hookAllConstructors(WebView.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!isNightMode()) return;
                    try {
                        ((WebView) param.thisObject).setBackgroundColor(OLED_BLACK);
                    } catch (Throwable ignored) {}
                }
            });

            XposedHelpers.findAndHookMethod(WebView.class, "setWebViewClient", WebViewClient.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    WebViewClient client = (WebViewClient) param.args[0];
                    if (client == null) return;
                    Class<?> cls = client.getClass();
                    if (!sHookedWebClients.add(cls)) return;

                    XC_MethodHook injectHook = new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            if (!isNightMode()) return;
                            WebView wv = (WebView) p.args[0];
                            String url = (String) p.args[1];
                            if (wv != null && isGoogleSerpUrl(url)) {
                                wv.setBackgroundColor(OLED_BLACK);
                                wv.evaluateJavascript(buildSearchOledJs(), null);
                            }
                        }
                    };

                    try {
                        XposedHelpers.findAndHookMethod(cls, "onPageCommitVisible", WebView.class, String.class, injectHook);
                    } catch (Throwable ignored) {}
                    try {
                        XposedHelpers.findAndHookMethod(cls, "onPageFinished", WebView.class, String.class, injectHook);
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}
    }

    private static boolean isGoogleSerpUrl(String url) {
        if (url == null || url.isEmpty() || url.startsWith("about:blank") || url.startsWith("data:")) {
            return true;
        }
        String u = url.toLowerCase();
        return u.contains("://www.google.") || u.contains("://google.") || u.contains(".google.com/");
    }

    private static String hexRgb(int color) {
        return String.format("#%06X", color & 0x00FFFFFF);
    }

    private static String buildSearchOledJs() {
        String accLight = hexRgb(sAccentLight);
        String accMid   = hexRgb(sAccentMid);
        String accCont  = hexRgb(sAccentContainer);
        String accDark  = hexRgb(sAccentDarkCont);

        return "(function(){"
                + "if(window.__gOledMono)return;window.__gOledMono=1;"
                + "var css='"
                + ":root{--COEmY:#000!important;--xhUGwc:#000!important;--m3c1:#000!important;--m3c2:#0f0f0f!important;"
                + "--m3c6:#0f0f0f!important;--m3c7:#141414!important;--m3c11:#e6e6e6!important;--m3c15:" + accLight + "!important;"
                + "--m3c17:#222!important;--YLNNHc:#e6e6e6!important;--IXoxUe:#9e9e9e!important;--TMYS9:" + accLight + "!important;"
                + "--JKqx2:" + accLight + "!important;--bbQxAb:#c6c6c6!important;--gS5jXb:#222!important;}"
                + "html,body,#main,#cnt,#rcnt,#center_col,#search,#rso,#top_nav,#appbar,.srp,.sfbg,header,footer,"
                + "[role=\"banner\"],[role=\"navigation\"],[role=\"main\"]{background:#000!important;background-color:#000!important;}"
                + "form[role=\"search\"]>div,textarea[name=\"q\"],input[name=\"q\"],.RNNXgb,.A8SBwf{"
                + "background:#141414!important;border-color:#262626!important;}"
                + ".g,.MjjYud,.mnr-c,.xpd,.kp-wholepage,.ULSxyf,[data-hveid]>.mnr-c{"
                + "background:#0a0a0a!important;border:1px solid #1e1e1e!important;border-radius:14px!important;}"
                + "a,a h3,[role=\"link\"],.LC20lb{color:" + accLight + "!important;}"
                + "a:visited,a:visited h3{color:" + accMid + "!important;}"
                + "[aria-selected=\"true\"],[aria-current=\"page\"]{background:" + accCont + "!important;color:#fff!important;border-color:#3a3a3a!important;}"
                + "button,[role=\"button\"]{border-color:#262626!important;}"
                + "[style*=\"background\"][style*=\"rgb(31, 31, 31)\"],[style*=\"background\"][style*=\"rgb(32, 33, 36)\"]{"
                + "background-color:#000!important;}"
                + "[style*=\"background\"][style*=\"rgb(48, 49, 52)\"],[style*=\"background\"][style*=\"rgb(40, 41, 44)\"]{"
                + "background-color:" + accDark + "!important;}"
                + "';"
                + "var st=document.getElementById('g-oled-mono');"
                + "if(!st){st=document.createElement('style');st.id='g-oled-mono';st.textContent=css;"
                + "(document.head||document.documentElement).appendChild(st);}"
                // Two-phase Read-Then-Write sweep driven by rAF + scoped MutationObserver (0 polling)
                + "var q=new Set(),raf=0;"
                + "function parseRgb(s){var m=/rgba?\\((\\d+),\\s*(\\d+),\\s*(\\d+)(?:,\\s*([\\d.]+))?\\)/.exec(s);return m?[+m[1],+m[2],+m[3],m[4]===undefined?1:+m[4]]:null;}"
                + "function flush(){raf=0;var nodes=Array.from(q);q.clear();var writes=[];"
                + "for(var i=0;i<nodes.length;i++){var el=nodes[i];if(!el||!el.isConnected)continue;"
                + "var tag=el.tagName;if(tag==='IMG'||tag==='VIDEO'||tag==='SVG'||tag==='CANVAS'||tag==='PATH')continue;"
                + "var cs=getComputedStyle(el);var bg=parseRgb(cs.backgroundColor);"
                + "if(bg&&bg[3]>0.5){var mx=Math.max(bg[0],bg[1],bg[2]),mn=Math.min(bg[0],bg[1],bg[2]);"
                + "if(mx-mn<=14&&mx>0&&mx<=40){writes.push([el,'#000']);}"
                + "else if(mx-mn<=14&&mx>40&&mx<=58){writes.push([el,'#121212']);}"
                + "else if(bg[2]>bg[1]&&bg[1]>=bg[0]&&(bg[2]-bg[0])>=20&&bg[2]<=130){writes.push([el,'" + accCont + "']);}}}"
                + "for(var j=0;j<writes.length;j++){writes[j][0].style.setProperty('background-color',writes[j][1],'important');}}"
                + "function schedule(root){if(!root||root.nodeType!==1)return;q.add(root);"
                + "var ch=root.querySelectorAll('div,section,article,header,nav,aside');"
                + "for(var i=0;i<ch.length&&i<350;i++)q.add(ch[i]);"
                + "if(!raf)raf=requestAnimationFrame(flush);}"
                + "schedule(document.body||document.documentElement);"
                + "new MutationObserver(function(ms){for(var i=0;i<ms.length;i++){var ad=ms[i].addedNodes;"
                + "for(var j=0;j<ad.length;j++)if(ad[j].nodeType===1)schedule(ad[j]);}})"
                + ".observe(document.documentElement,{childList:true,subtree:true});"
                + "})();";
    }
}
