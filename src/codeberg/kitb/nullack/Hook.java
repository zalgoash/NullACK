package org.codeberg.kitb.nullack;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.telephony.SmsMessage;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class Hook implements IXposedHookLoadPackage {

    private static final String PROP_PATH = "/data/data/com.android.phone/radio.prop";
    private static final String PROP_PATH_DE = "/data/user_de/0/com.android.phone/radio.prop";
    private static final String LOG_PATH = "/data/data/com.android.phone/radio.log";
    private static final String LOG_PATH_DE = "/data/user_de/0/com.android.phone/radio.log";
    private static final String NOTIF_CHANNEL = "nullstate_alerts";

    private static final String DEFAULT_PROP =
        "sms.nack=true\n"
            + "sms.drop_all=false\n"
            + "sms.block_special=true\n"
            + "sms.block_wap_push=true\n"
            + "sms.block_data=true\n"
            + "call.nullstate=false\n"
            + "call.volte_nullstate=false\n"
            + "call.notify=true\n"
            + "call.return_delay_ms=4000\n"
            + "call.cooldown_ms=8000\n"
            + "debug.log=false\n";

    private static final int RESULT_HANDLED = 1;
    private static final int RESULT_GENERIC_ERROR = 2;
    private static final int GSM_CAUSE_UNSPECIFIED = 0xff;
    private static final int PORT_WAP_PUSH = 2948;
    private static final int PORT_WAP_PUSH_SECURE = 2949;
    private static final int MODE_LTE_ONLY = 11;
    private static final int MODE_AUTO_FALLBACK = 9;

    private static final Object CFG_LOCK = new Object();
    private static volatile Cfg cfg = new Cfg();
    private static long cfgMtime = -1L;
    private static long cfgSize = -1L;
    private static String cfgPath;

    private final ThreadLocal<Boolean> nackGsm = ThreadLocal.withInitial(() -> false);
    private final ThreadLocal<Boolean> nackIms = ThreadLocal.withInitial(() -> false);

    private final Map<String, Boolean> seen = new LinkedHashMap<String, Boolean>(128, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > 256;
        }
    };

    private final Map<Integer, Long> lastBounce = new ConcurrentHashMap<>();
    private final Map<Integer, Long> lastVolteNotif = new ConcurrentHashMap<>();
    private final Map<Integer, Boolean> bouncing = new ConcurrentHashMap<>();
    private final Map<Integer, Integer> origRafMap = new ConcurrentHashMap<>();
    private final Map<Integer, Integer> notifIds = new ConcurrentHashMap<>();
    private Handler mainHandler;

    private static final class Cfg {
        boolean smsNack = true;
        boolean smsDropAll = false;
        boolean smsBlockSpecial = true;
        boolean smsBlockWapPush = true;
        boolean smsBlockData = true;
        boolean callNullstate = false;
        boolean callVolteNullstate = false;
        boolean callNotify = true;
        long callReturnDelayMs = 4000L;
        long callCooldownMs = 8000L;
        boolean debugLog = false;
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"com.android.phone".equals(lpparam.packageName)) {
            return;
        }

        Cfg c = readCfg();
        writeLog(c, "init sdk=" + Build.VERSION.SDK_INT + " model=" + Build.MODEL);

        ClassLoader cl = lpparam.classLoader;
        hookSms(cl);
        hookCalls(cl);
        hookVolte(cl);
    }

    private void hookSms(ClassLoader cl) {
        Class<?> inbound = XposedHelpers.findClassIfExists("com.android.internal.telephony.InboundSmsHandler", cl);
        if (inbound == null) {
            return;
        }

        XposedBridge.hookAllMethods(inbound, "handleNewSms", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                nackGsm.set(false);
                Cfg c = readCfg();
                SmsMessage sms = getSms(param.args);
                if (sms == null || sms.isStatusReportMessage()) {
                    return;
                }

                String special = specialType(sms);
                boolean block = c.smsDropAll || shouldBlock(special, c);
                boolean dup = false;

                if (c.smsNack || block) {
                    String key = smsKey(sms);
                    synchronized (seen) {
                        dup = seen.containsKey(key);
                        if (!dup && !c.smsDropAll && c.smsNack) {
                            seen.put(key, Boolean.TRUE);
                        }
                    }
                }

                if (special != null) {
                    logSpecialSms(c, special, "GSM", sms, block, dup);
                }

                if (block || (c.smsNack && dup)) {
                    sendGsmNack(param.thisObject);
                    param.setResult(null);
                    return;
                }

                if (c.smsNack) {
                    nackGsm.set(true);
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                nackGsm.set(false);
            }
        });

        XposedBridge.hookAllMethods(inbound, "handleInjectSms", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                nackIms.set(false);
                Cfg c = readCfg();
                SmsMessage sms = getSms(param.args);
                if (sms == null || sms.isStatusReportMessage()) {
                    return;
                }

                String special = specialType(sms);
                boolean block = c.smsDropAll || shouldBlock(special, c);
                boolean dup = false;

                if (c.smsNack || block) {
                    String key = smsKey(sms);
                    synchronized (seen) {
                        dup = seen.containsKey(key);
                        if (!dup && !c.smsDropAll && c.smsNack) {
                            seen.put(key, Boolean.TRUE);
                        }
                    }
                }

                if (special != null) {
                    logSpecialSms(c, special, "IMS", sms, block, dup);
                }

                if (block || (c.smsNack && dup)) {
                    sendImsNack(XposedHelpers.getObjectField(param.args[0], "userObj"));
                    param.setResult(null);
                    return;
                }

                if (c.smsNack) {
                    nackIms.set(true);
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                nackIms.set(false);
            }
        });

        XposedBridge.hookAllMethods(inbound, "dispatchMessage", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (nackIms.get() && Integer.valueOf(RESULT_HANDLED).equals(param.getResult())) {
                    param.setResult(RESULT_GENERIC_ERROR);
                }
            }
        });

        XC_MethodHook ackHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (nackGsm.get() && param.args.length >= 2) {
                    param.args[0] = false;
                    param.args[1] = RESULT_GENERIC_ERROR;
                }
            }
        };

        Class<?> gsm = XposedHelpers.findClassIfExists("com.android.internal.telephony.gsm.GsmInboundSmsHandler", cl);
        if (gsm != null) {
            XposedBridge.hookAllMethods(gsm, "acknowledgeLastIncomingSms", ackHook);
        }

        Class<?> cdma = XposedHelpers.findClassIfExists("com.android.internal.telephony.cdma.CdmaInboundSmsHandler", cl);
        if (cdma != null) {
            XposedBridge.hookAllMethods(cdma, "acknowledgeLastIncomingSms", ackHook);
        }

        Class<?> ril = XposedHelpers.findClassIfExists("com.android.internal.telephony.RIL", cl);
        if (ril != null) {
            XposedBridge.hookAllMethods(ril, "acknowledgeLastIncomingGsmSms", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (nackGsm.get() && param.args.length >= 2) {
                        param.args[0] = false;
                        param.args[1] = GSM_CAUSE_UNSPECIFIED;
                    }
                }
            });
        }

        Class<?> wapPush = XposedHelpers.findClassIfExists("com.android.internal.telephony.WapPushOverSms", cl);
        if (wapPush != null) {
            XposedBridge.hookAllMethods(wapPush, "dispatchWapPdu", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Cfg c = readCfg();
                    if (!c.smsBlockWapPush) {
                        return;
                    }
                    int len = param.args.length > 0 && param.args[0] instanceof byte[]
                        ? ((byte[]) param.args[0]).length
                        : 0;
                    String msg = "[SmsAlert] type=WAP_PUSH_DISPATCH blocked=true pduLen=" + len;
                    XposedBridge.log(msg);
                    writeLog(c, msg);
                    param.setResult(RESULT_GENERIC_ERROR);
                }
            });
        }
    }

    private void hookCalls(ClassLoader cl) {
        Class<?> sst = XposedHelpers.findClassIfExists("com.android.internal.telephony.ServiceStateTracker", cl);
        if (sst != null) {
            XposedBridge.hookAllMethods(sst, "handlePollStateResultMessage", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Cfg c = readCfg();
                        if (!c.callNullstate || param.args.length < 2 || param.args[1] == null) {
                            return;
                        }

                        Object ar = param.args[1];
                        if (XposedHelpers.getObjectField(ar, "exception") != null) {
                            return;
                        }

                        Object res = XposedHelpers.getObjectField(ar, "result");
                        if (res == null || !res.getClass().getName().endsWith("NetworkRegistrationInfo")) {
                            return;
                        }

                        if (((Number) XposedHelpers.callMethod(res, "getTransportType")).intValue() != 1) {
                            return;
                        }

                        int tech = ((Number) XposedHelpers.callMethod(res, "getAccessNetworkTechnology")).intValue();
                        if (!isCsTech(tech)) {
                            return;
                        }

                        Object oldSs = XposedHelpers.getObjectField(param.thisObject, "mSS");
                        Object phone = XposedHelpers.getObjectField(param.thisObject, "mPhone");
                        if (oldSs == null || phone == null) {
                            return;
                        }

                        if (isLteRat(voiceRat(oldSs)) || isLteRat(dataRat(oldSs))) {
                            if (callBusy(phone)) {
                                return;
                            }
                            bounce(c, phoneId(phone), getRil(phone), phone, cl);
                        }
                    } catch (Throwable t) {
                        writeLog(cfg, "pollResult err=" + t.getMessage());
                    }
                }
            });

            XposedBridge.hookAllMethods(sst, "pollStateDone", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Cfg c = readCfg();
                        if (!c.callNullstate) {
                            return;
                        }

                        Object oldSs = XposedHelpers.getObjectField(param.thisObject, "mSS");
                        Object newSs = XposedHelpers.getObjectField(param.thisObject, "mNewSS");
                        Object phone = XposedHelpers.getObjectField(param.thisObject, "mPhone");
                        if (oldSs == null || newSs == null || phone == null) {
                            return;
                        }

                        int ov = voiceRat(oldSs);
                        int od = dataRat(oldSs);
                        int nv = voiceRat(newSs);
                        int nd = dataRat(newSs);
                        if (ov == nv && od == nd) {
                            return;
                        }

                        boolean wasLte = isLteRat(ov) || isLteRat(od);
                        boolean nowCs = isCsRat(nv) || isCsRat(nd);
                        boolean stillLte = isLteRat(nv) || isLteRat(nd);

                        if (wasLte && nowCs && !stillLte && !callBusy(phone)) {
                            bounce(c, phoneId(phone), getRil(phone), phone, cl);
                        }
                    } catch (Throwable t) {
                        writeLog(cfg, "pollDone err=" + t.getMessage());
                    }
                }
            });
        }

        Class<?> ct = XposedHelpers.findClassIfExists("com.android.internal.telephony.GsmCdmaCallTracker", cl);
        if (ct != null) {
            XposedBridge.hookAllMethods(ct, "handlePollCalls", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length == 0 || param.args[0] == null) {
                            return;
                        }

                        Object phone = XposedHelpers.getObjectField(param.thisObject, "mPhone");
                        int sim = phoneId(phone);
                        if (!Boolean.TRUE.equals(bouncing.get(sim))) {
                            return;
                        }

                        Cfg c = readCfg();
                        if (!c.callNotify) {
                            return;
                        }

                        Object res = XposedHelpers.getObjectField(param.args[0], "result");
                        if (!(res instanceof List)) {
                            return;
                        }

                        for (Object dc : (List<?>) res) {
                            if (dc == null) {
                                continue;
                            }
                            Object state = XposedHelpers.getObjectField(dc, "state");
                            if (state != null) {
                                String s = state.toString();
                                if ("INCOMING".equals(s) || "WAITING".equals(s)) {
                                    String num = (String) XposedHelpers.getObjectField(dc, "number");
                                    if (num != null && !num.isEmpty()) {
                                        notifyBlocked(c, phone, sim, num, true);
                                    }
                                    break;
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        }

        Class<?> phoneCls = XposedHelpers.findClassIfExists("com.android.internal.telephony.Phone", cl);
        if (phoneCls != null) {
            XposedBridge.hookAllMethods(phoneCls, "notifyNewRingingConnectionP", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    int sim = phoneId(param.thisObject);
                    if (Boolean.TRUE.equals(bouncing.get(sim))) {
                        param.setResult(null);
                        return;
                    }
                    if (param.args.length > 0 && isImsConn(param.args[0])) {
                        Cfg c = readCfg();
                        if (!c.callVolteNullstate) {
                            return;
                        }
                        String num = connAddress(param.args[0]);
                        writeLog(c, "volte_p sim=" + sim + " num=" + (num != null ? num : "unknown"));
                        if (c.callNotify) {
                            notifyVolteBlocked(c, param.thisObject, sim, num);
                        }
                        param.setResult(null);
                    }
                }
            });
        }
    }

    private void hookVolte(ClassLoader cl) {
        Class<?> imsPhone = XposedHelpers.findClassIfExists("com.android.internal.telephony.imsphone.ImsPhone", cl);
        if (imsPhone == null) {
            return;
        }

        XposedBridge.hookAllMethods(imsPhone, "notifyNewRingingConnection", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    Cfg c = readCfg();
                    if (!c.callVolteNullstate) {
                        return;
                    }
                    int sim = phoneId(param.thisObject);
                    String num = param.args.length > 0 ? connAddress(param.args[0]) : null;
                    writeLog(c, "volte sim=" + sim + " num=" + (num != null ? num : "unknown"));
                    if (c.callNotify) {
                        notifyVolteBlocked(c, param.thisObject, sim, num);
                    }
                    param.setResult(null);
                } catch (Throwable t) {
                    writeLog(cfg, "volte err=" + t.getMessage());
                }
            }
        });

        XposedBridge.hookAllMethods(imsPhone, "notifyIncomingRing", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (readCfg().callVolteNullstate) {
                    param.setResult(null);
                }
            }
        });
    }

    private synchronized Handler handler() {
        if (mainHandler == null) {
            mainHandler = new Handler(Looper.getMainLooper());
        }
        return mainHandler;
    }

    private synchronized void bounce(Cfg c, int sim, Object ril, Object phone, ClassLoader cl) {
        long now = System.currentTimeMillis();
        Long prev = lastBounce.get(sim);
        if (prev != null && (now - prev) < c.callCooldownMs) {
            return;
        }

        int lteRaf = rafFromMode(cl, MODE_LTE_ONLY);
        int origRaf = savedOrCurrentRaf(sim, phone, lteRaf);
        if (origRaf == 0 || origRaf == lteRaf) {
            return;
        }

        lastBounce.put(sim, now);
        bouncing.put(sim, true);
        origRafMap.put(sim, origRaf);

        writeLog(c, "csfb sim=" + sim + " orig=" + origRaf + " lte=" + lteRaf);
        setNetMode(c, ril, phone, lteRaf, MODE_LTE_ONLY, "lte");

        if (c.callNotify) {
            notifyBlocked(c, phone, sim, null, false);
        }

        int restoreMode = modeFromRaf(cl, origRaf);
        handler().postDelayed(() -> {
            Cfg latest = readCfg();
            writeLog(latest, "restore sim=" + sim + " raf=" + origRaf);
            setNetMode(latest, ril, phone, origRaf, restoreMode, "restore");
            bouncing.put(sim, false);
        }, c.callReturnDelayMs);
    }

    private void setNetMode(Cfg c, Object ril, Object phone, int raf, int legacyMode, String tag) {
        Message cb = c.debugLog ? replyMsg(c, tag + ":" + raf) : null;
        long token = Binder.clearCallingIdentity();
        try {
            if (Build.VERSION.SDK_INT >= 31 && ril != null) {
                try {
                    XposedHelpers.callMethod(
                        ril,
                        "setAllowedNetworkTypesBitmap",
                        new Class<?>[] { int.class, Message.class },
                        raf,
                        cb
                    );
                    return;
                } catch (Throwable ignored) {
                }
            }

            if (ril != null) {
                try {
                    XposedHelpers.callMethod(
                        ril,
                        "setPreferredNetworkType",
                        new Class<?>[] { int.class, Message.class },
                        legacyMode,
                        cb
                    );
                    return;
                } catch (Throwable ignored) {
                }
            }

            if (phone != null) {
                try {
                    if (Build.VERSION.SDK_INT >= 31) {
                        XposedHelpers.callMethod(
                            phone,
                            "setAllowedNetworkTypes",
                            new Class<?>[] { int.class, long.class, Message.class },
                            0,
                            (long) raf,
                            cb
                        );
                    } else {
                        XposedHelpers.callMethod(
                            phone,
                            "setPreferredNetworkType",
                            new Class<?>[] { int.class, Message.class },
                            legacyMode,
                            cb
                        );
                    }
                } catch (Throwable t) {
                    writeLog(c, "setNetMode err tag=" + tag + " msg=" + t.getMessage());
                }
            }
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private void notifyVolteBlocked(Cfg c, Object phone, int sim, String number) {
        long now = System.currentTimeMillis();
        Long prev = lastVolteNotif.get(sim);
        if (prev != null && (now - prev) < 2000L) {
            return;
        }
        lastVolteNotif.put(sim, now);
        notifyBlocked(c, defaultPhone(phone), sim, number, false);
    }

    private void notifyBlocked(Cfg c, Object phone, int sim, String number, boolean update) {
        if (phone == null) {
            return;
        }
        long token = Binder.clearCallingIdentity();
        try {
            Context ctx = (Context) XposedHelpers.callMethod(phone, "getContext");
            if (ctx == null) {
                return;
            }
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }

            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(
                    NOTIF_CHANNEL,
                    "NullState",
                    NotificationManager.IMPORTANCE_HIGH
                );
                nm.createNotificationChannel(ch);
            }

            int id;
            if (update && notifIds.containsKey(sim)) {
                id = notifIds.get(sim);
            } else {
                id = (int) (System.currentTimeMillis() & 0x7fffffff);
                notifIds.put(sim, id);
            }

            String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
            String title = "NullState (SIM " + (sim + 1) + ")";
            String text = (number != null && !number.isEmpty())
                ? "Blocked call from " + number + " (" + ts + ")"
                : "Blocked incoming call (" + ts + ")";

            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(ctx, NOTIF_CHANNEL)
                : new Notification.Builder(ctx);

            Notification n = b
                .setSmallIcon(android.R.drawable.stat_notify_missed_call)
                .setContentTitle(title)
                .setContentText(text)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .setAutoCancel(true)
                .build();

            nm.notify(id, n);
        } catch (Throwable t) {
            writeLog(c, "notify err=" + t.getMessage());
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static Cfg readCfg() {
        try {
            File f = propFile();
            if (!f.exists()) {
                synchronized (CFG_LOCK) {
                    if (!f.exists()) {
                        initProp(f);
                    }
                }
            }

            if (!f.exists() || !f.canRead()) {
                return cfg;
            }

            String path = f.getPath();
            long mtime = f.lastModified();
            long size = f.length();
            if (size == 0L) {
                return cfg;
            }
            if (path.equals(cfgPath) && mtime == cfgMtime && size == cfgSize) {
                return cfg;
            }

            synchronized (CFG_LOCK) {
                if (path.equals(cfgPath) && mtime == cfgMtime && size == cfgSize) {
                    return cfg;
                }

                Properties p = new Properties();
                try (InputStreamReader r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8)) {
                    p.load(r);
                }

                Cfg next = new Cfg();
                next.smsNack = boolProp(p, "sms.nack", true);
                next.smsDropAll = boolProp(p, "sms.drop_all", false);
                next.smsBlockSpecial = boolProp(p, "sms.block_special", true);
                next.smsBlockWapPush = boolProp(p, "sms.block_wap_push", true);
                next.smsBlockData = boolProp(p, "sms.block_data", true);
                next.callNullstate = boolProp(p, "call.nullstate", false);
                next.callVolteNullstate = boolProp(p, "call.volte_nullstate", false);
                next.callNotify = boolProp(p, "call.notify", true);
                next.callReturnDelayMs = longProp(p, "call.return_delay_ms", 4000L, 500L, 30000L);
                next.callCooldownMs = longProp(p, "call.cooldown_ms", 8000L, 1000L, 60000L);
                next.debugLog = boolProp(p, "debug.log", false);

                cfg = next;
                cfgMtime = mtime;
                cfgSize = size;
                cfgPath = path;
                return next;
            }
        } catch (Throwable ignored) {
            return cfg;
        }
    }

    private static File propFile() {
        File primary = new File(PROP_PATH);
        if (primary.exists() && primary.canRead()) {
            return primary;
        }
        File dir = primary.getParentFile();
        if (dir != null && dir.isDirectory() && dir.canWrite()) {
            return primary;
        }
        return new File(PROP_PATH_DE);
    }

    private static void initProp(File f) {
        try {
            File dir = f.getParentFile();
            if (dir != null && !dir.exists()) {
                dir.mkdirs();
            }
            try (FileWriter fw = new FileWriter(f, false)) {
                fw.write(DEFAULT_PROP);
                fw.flush();
            }
            f.setReadable(true, false);
        } catch (Throwable ignored) {
        }
    }

    private static boolean boolProp(Properties p, String key, boolean def) {
        String v = p.getProperty(key);
        if (v == null) {
            return def;
        }
        v = v.trim().toLowerCase(Locale.US);
        if ("true".equals(v) || "1".equals(v) || "on".equals(v) || "yes".equals(v)) {
            return true;
        }
        if ("false".equals(v) || "0".equals(v) || "off".equals(v) || "no".equals(v)) {
            return false;
        }
        return def;
    }

    private static long longProp(Properties p, String key, long def, long min, long max) {
        String v = p.getProperty(key);
        if (v == null) {
            return def;
        }
        try {
            long n = Long.parseLong(v.trim());
            if (n < min) {
                return min;
            }
            if (n > max) {
                return max;
            }
            return n;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static SmsMessage getSms(Object[] args) {
        if (args == null || args.length == 0 || args[0] == null) {
            return null;
        }
        try {
            if (XposedHelpers.getObjectField(args[0], "exception") != null) {
                return null;
            }
            Object res = XposedHelpers.getObjectField(args[0], "result");
            return res instanceof SmsMessage ? (SmsMessage) res : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int getDestPort(SmsMessage sms) {
        try {
            Object wrapped = XposedHelpers.getObjectField(sms, "mWrappedSmsMessage");
            if (wrapped == null) {
                return -1;
            }
            Object udh = XposedHelpers.callMethod(wrapped, "getUserDataHeader");
            if (udh == null) {
                return -1;
            }
            Object portAddrs = XposedHelpers.getObjectField(udh, "portAddrs");
            if (portAddrs == null) {
                return -1;
            }
            return XposedHelpers.getIntField(portAddrs, "destPort");
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static String specialType(SmsMessage sms) {
        try {
            int pid = sms.getProtocolIdentifier();
            SmsMessage.MessageClass cls = sms.getMessageClass();

            if (pid == 0x40) {
                return "TYPE_0";
            }
            if (pid >= 0x7c && pid <= 0x7f) {
                return "USIM_OTA";
            }

            int port = getDestPort(sms);
            if (port == PORT_WAP_PUSH || port == PORT_WAP_PUSH_SECURE) {
                return "WAP_PUSH";
            }
            if (cls == SmsMessage.MessageClass.CLASS_0) {
                return "CLASS_0";
            }
            if (port >= 0) {
                return "DATA_PORT_" + port;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean shouldBlock(String type, Cfg c) {
        if (type == null) {
            return false;
        }
        if ("WAP_PUSH".equals(type)) {
            return c.smsBlockWapPush;
        }
        if (type.startsWith("DATA_PORT_")) {
            return c.smsBlockData;
        }
        return c.smsBlockSpecial;
    }

    private static void sendGsmNack(Object handler) {
        try {
            XposedHelpers.callMethod(
                handler,
                "acknowledgeLastIncomingSms",
                new Class<?>[] { boolean.class, int.class, Message.class },
                false,
                RESULT_GENERIC_ERROR,
                null
            );
        } catch (Throwable ignored) {
        }
    }

    private static void sendImsNack(Object cb) {
        if (cb == null) {
            return;
        }
        try {
            XposedHelpers.callMethod(cb, "onSmsInjectedResult", RESULT_GENERIC_ERROR);
        } catch (Throwable ignored) {
        }
    }

    private static void logSpecialSms(Cfg c, String type, String path, SmsMessage sms, boolean blocked, boolean dup) {
        try {
            byte[] pdu = sms.getPdu();
            int port = getDestPort(sms);
            String msg = "[SmsAlert] type=" + type
                + " path=" + path
                + " blocked=" + blocked
                + " dup=" + dup
                + " from=" + sms.getOriginatingAddress()
                + " smsc=" + sms.getServiceCenterAddress()
                + " pid=0x" + Integer.toHexString(sms.getProtocolIdentifier())
                + " cls=" + sms.getMessageClass()
                + " port=" + port
                + " pduLen=" + (pdu != null ? pdu.length : 0);
            XposedBridge.log(msg);
            writeLog(c, msg);
        } catch (Throwable ignored) {
        }
    }

    private static String smsKey(SmsMessage sms) {
        String addr = sms.getOriginatingAddress();
        String body = sms.getMessageBody();
        return (addr != null ? addr : "") + '\0' + sms.getTimestampMillis() + '\0' + (body != null ? body : "");
    }

    private int savedOrCurrentRaf(int sim, Object phone, int lteRaf) {
        int cur = effectiveRaf(phone);
        if (cur != 0 && cur != lteRaf) {
            return cur;
        }
        Integer cached = origRafMap.get(sim);
        if (cached != null && cached != 0 && cached != lteRaf) {
            return cached;
        }
        return 0;
    }

    private static boolean callBusy(Object phone) {
        try {
            Object ct = XposedHelpers.getObjectField(phone, "mCT");
            if (ct != null && XposedHelpers.getObjectField(ct, "mPendingMO") != null) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return callStateBusy(phone, "getForegroundCall") || callStateBusy(phone, "getBackgroundCall");
    }

    private static boolean callStateBusy(Object phone, String getter) {
        try {
            Object call = XposedHelpers.callMethod(phone, getter);
            if (call == null) {
                return false;
            }
            Object state = XposedHelpers.callMethod(call, "getState");
            if (state == null) {
                return false;
            }
            String s = state.toString();
            return "DIALING".equals(s) || "ALERTING".equals(s) || "ACTIVE".equals(s) || "HOLDING".equals(s);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isImsConn(Object conn) {
        return conn != null && conn.getClass().getName().contains("ImsPhoneConnection");
    }

    private static String connAddress(Object conn) {
        if (conn == null) {
            return null;
        }
        try {
            Object addr = XposedHelpers.callMethod(conn, "getAddress");
            return addr instanceof String ? (String) addr : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object defaultPhone(Object phone) {
        if (phone == null) {
            return null;
        }
        try {
            Object def = XposedHelpers.callMethod(phone, "getDefaultPhone");
            if (def != null) {
                return def;
            }
        } catch (Throwable ignored) {
        }
        return phone;
    }

    private static boolean isLteRat(int rat) {
        return rat == 14 || rat == 19 || rat == 20;
    }

    private static boolean isCsRat(int rat) {
        switch (rat) {
            case 1:
            case 2:
            case 3:
            case 9:
            case 10:
            case 11:
            case 15:
            case 16:
                return true;
            default:
                return false;
        }
    }

    private static boolean isCsTech(int tech) {
        switch (tech) {
            case 1:
            case 2:
            case 3:
            case 8:
            case 9:
            case 10:
            case 15:
            case 16:
                return true;
            default:
                return false;
        }
    }

    private static int voiceRat(Object ss) {
        try {
            return ((Number) XposedHelpers.callMethod(ss, "getRilVoiceRadioTechnology")).intValue();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static int dataRat(Object ss) {
        try {
            return ((Number) XposedHelpers.callMethod(ss, "getRilDataRadioTechnology")).intValue();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static int effectiveRaf(Object phone) {
        if (phone == null) {
            return 0;
        }
        try {
            int eff = ((Number) XposedHelpers.callMethod(phone, "getEffectiveAllowedNetworkTypes")).intValue();
            if (eff != 0) {
                return eff;
            }
        } catch (Throwable ignored) {
        }
        try {
            int user = ((Number) XposedHelpers.callMethod(phone, "getAllowedNetworkTypes", 0)).intValue();
            if (user != 0) {
                return user;
            }
        } catch (Throwable ignored) {
        }
        try {
            int modem = ((Number) XposedHelpers.callMethod(phone, "getRadioAccessFamily")).intValue();
            if (modem != 0) {
                return modem;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static int rafFromMode(ClassLoader cl, int mode) {
        try {
            Class<?> raf = XposedHelpers.findClass("android.telephony.RadioAccessFamily", cl);
            return ((Number) XposedHelpers.callStaticMethod(raf, "getRafFromNetworkType", mode)).intValue();
        } catch (Throwable ignored) {
            return 0x41000;
        }
    }

    private static int modeFromRaf(ClassLoader cl, int rafVal) {
        try {
            Class<?> raf = XposedHelpers.findClass("android.telephony.RadioAccessFamily", cl);
            int mode = ((Number) XposedHelpers.callStaticMethod(raf, "getNetworkTypeFromRaf", rafVal)).intValue();
            if (mode >= 0) {
                return mode;
            }
        } catch (Throwable ignored) {
        }
        return MODE_AUTO_FALLBACK;
    }

    private static Object getRil(Object phone) {
        try {
            return XposedHelpers.getObjectField(phone, "mCi");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int phoneId(Object phone) {
        if (phone == null) {
            return 0;
        }
        try {
            return ((Number) XposedHelpers.callMethod(phone, "getPhoneId")).intValue();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static Message replyMsg(Cfg c, String label) {
        Handler h = new Handler(Looper.getMainLooper(), msg -> {
            try {
                Object ar = msg.obj;
                Object ex = ar != null ? XposedHelpers.getObjectField(ar, "exception") : null;
                writeLog(c, "reply " + label + " " + (ex == null ? "ok" : "err=" + ex));
            } catch (Throwable ignored) {
            }
            return true;
        });
        return Message.obtain(h);
    }

    private static synchronized void writeLog(Cfg c, String msg) {
        if (c == null || !c.debugLog) {
            return;
        }
        String line = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date()) + " " + msg + "\n";
        if (!appendFile(LOG_PATH, line)) {
            appendFile(LOG_PATH_DE, line);
        }
    }

    private static boolean appendFile(String path, String line) {
        try (FileWriter fw = new FileWriter(new File(path), true)) {
            fw.write(line);
            fw.flush();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}