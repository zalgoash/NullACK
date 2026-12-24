package org.codeberg.kitb.nullack;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.PersistableBundle;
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
            + "sms.nack_mode=generic\n"
            + "sms.drop_all=false\n"
            + "sms.block_special=true\n"
            + "sms.block_wap_push=true\n"
            + "sms.block_data=false\n"
            + "sms.block_cb=false\n"
            + "sms.notify_class0=true\n"
            + "alert.notify=true\n"
            + "call.nullstate=false\n"
            + "call.volte_nullstate=false\n"
            + "call.volte_reject_code=0\n"
            + "call.notify=true\n"
            + "call.return_delay_ms=4000\n"
            + "call.cooldown_ms=8000\n"
            + "call.retry_delay_ms=500\n"
            + "net.block_2g=false\n"
            + "net.block_supl=false\n"
            + "net.block_eap_sim=false\n"
            + "net.block_pdn_supl=false\n"
            + "net.block_pdn_xcap=false\n"
            + "net.block_pdn_fota=false\n"
            + "net.block_pdn_cbs=false\n"
            + "ims.block_uce=false\n"
            + "ims.block_ut=false\n"
            + "ims.block_ussd=false\n"
            + "sim.block_stk_bip=false\n"
            + "sim.block_stk_loc=false\n"
            + "sim.block_stk_sms=false\n"
            + "debug.log=false\n";

    private static final int RESULT_HANDLED = 1;
    private static final int RESULT_GENERIC_ERROR = 2;
    private static final int RESULT_OUT_OF_MEMORY = 3;
    private static final int GSM_CAUSE_MEM_EXCEEDED = 0xd3;
    private static final int GSM_CAUSE_UNSPECIFIED = 0xff;
    private static final int PORT_WAP_PUSH = 2948;
    private static final int PORT_WAP_PUSH_SECURE = 2949;
    private static final int MODE_LTE_ONLY = 11;
    private static final int MODE_AUTO_FALLBACK = 9;
    private static final int APPTYPE_ISIM = 5;
    private static final int AUTHTYPE_EAP_SIM = 128;
    private static final int AUTHTYPE_EAP_AKA = 129;
    private static final int APN_TYPE_DEFAULT = 17;
    private static final int APN_TYPE_SUPL = 4;
    private static final int APN_TYPE_FOTA = 32;
    private static final int APN_TYPE_IMS = 64;
    private static final int APN_TYPE_CBS = 128;
    private static final int APN_TYPE_XCAP = 2048;
    private static final int DATA_ERR_UNSUPPORTED = 1;
    private static final int IMS_CODE_USER_DECLINE = 504;
    private static final int IMS_CODE_UT_NOT_SUPPORTED = 801;
    private static final int USSD_MODE_REQUEST = 1;

    private static final Object CFG_LOCK = new Object();
    private static volatile Cfg cfg = new Cfg();
    private static volatile boolean suplBlockedFlag = false;
    private static volatile boolean alertNotifyFlag = true;
    private static volatile Context phoneCtx;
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
    private final Map<Integer, Long> last2gStrip = new ConcurrentHashMap<>();
    private final Map<Integer, Long> lastEapNotif = new ConcurrentHashMap<>();
    private final Map<String, Long> lastUceNotif = new ConcurrentHashMap<>();
    private final Map<String, Long> lastPdnNotif = new ConcurrentHashMap<>();
    private final Map<String, Long> lastUtNotif = new ConcurrentHashMap<>();
    private final Map<Integer, Long> lastCbNotif = new ConcurrentHashMap<>();
    private final Map<String, Long> lastStkNotif = new ConcurrentHashMap<>();
    private final Map<Integer, Boolean> bouncing = new ConcurrentHashMap<>();
    private final Map<Integer, Integer> origRafMap = new ConcurrentHashMap<>();
    private final Map<Integer, Integer> notifIds = new ConcurrentHashMap<>();
    private Handler mainHandler;

    private static final class Cfg {
        boolean smsNack = true;
        boolean smsNackOom = false;
        boolean smsDropAll = false;
        boolean smsBlockSpecial = true;
        boolean smsBlockWapPush = true;
        boolean smsBlockData = false;
        boolean smsBlockCb = false;
        boolean smsNotifyClass0 = true;
        boolean alertNotify = true;
        boolean callNullstate = false;
        boolean callVolteNullstate = false;
        int callVolteRejectCode = 0;
        boolean callNotify = true;
        long callReturnDelayMs = 4000L;
        long callCooldownMs = 8000L;
        long callRetryDelayMs = 500L;
        boolean netBlock2g = false;
        boolean netBlockSupl = false;
        boolean netBlockEapSim = false;
        boolean netBlockPdnSupl = false;
        boolean netBlockPdnXcap = false;
        boolean netBlockPdnFota = false;
        boolean netBlockPdnCbs = false;
        boolean imsBlockUce = false;
        boolean imsBlockUt = false;
        boolean imsBlockUssd = false;
        boolean simBlockStkBip = false;
        boolean simBlockStkLoc = false;
        boolean simBlockStkSms = false;
        boolean debugLog = false;
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        ClassLoader cl = lpparam.classLoader;

        if ("android".equals(lpparam.packageName)) {
            hookSystemGnss(cl);
            return;
        }

        if (!"com.android.phone".equals(lpparam.packageName)) {
            return;
        }

        Cfg c = readCfg();
        writeLog(c, "init sdk=" + Build.VERSION.SDK_INT + " model=" + Build.MODEL);

        hookSms(cl);
        hookCalls(cl);
        hookVolte(cl);
        hookBlock2g(cl);
        hookCarrierConfig(cl);
        hookPrivacy(cl);
        hookDataPdn(cl);
        hookImsUtUssd(cl);
        hookCellBroadcast(cl);
        hookStk(cl);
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
                        if (!dup && (c.smsNack || special != null)) {
                            seen.put(key, Boolean.TRUE);
                        }
                    }
                }

                if (special != null) {
                    logSpecialSms(c, special, "GSM", sms, block, dup);
                }

                if (block && special != null && !dup && shouldNotifySms(special, c)) {
                    notifySmsAlert(c, param.thisObject, special, "GSM", sms);
                }

                if (block || (c.smsNack && dup)) {
                    sendGsmNack(param.thisObject, smsNackResult(c));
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
                        if (!dup && (c.smsNack || special != null)) {
                            seen.put(key, Boolean.TRUE);
                        }
                    }
                }

                if (special != null) {
                    logSpecialSms(c, special, "IMS", sms, block, dup);
                }

                if (block && special != null && !dup && shouldNotifySms(special, c)) {
                    notifySmsAlert(c, param.thisObject, special, "IMS", sms);
                }

                if (block || (c.smsNack && dup)) {
                    sendImsNack(XposedHelpers.getObjectField(param.args[0], "userObj"), smsNackResult(c));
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
                    param.setResult(smsNackResult(readCfg()));
                }
            }
        });

        XC_MethodHook ackHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (nackGsm.get() && param.args.length >= 2) {
                    param.args[0] = false;
                    param.args[1] = smsNackResult(readCfg());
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
                        param.args[1] = gsmNackCause(readCfg());
                    }
                }
            });

            XposedBridge.hookAllMethods(ril, "reportSmsMemoryStatus", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Cfg c = readCfg();
                    if (!c.smsNack || !c.smsNackOom) {
                        return;
                    }
                    if (param.args == null || param.args.length == 0 || !Boolean.TRUE.equals(param.args[0])) {
                        return;
                    }
                    writeLog(c, "smma blocked available=true");
                    completeAsyncOk(findMessageArg(param.args), cl);
                    param.setResult(null);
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
                    byte[] pdu = param.args.length > 0 && param.args[0] instanceof byte[]
                        ? (byte[]) param.args[0]
                        : null;
                    int len = pdu != null ? pdu.length : 0;
                    String addr = param.args.length > 3 && param.args[3] instanceof String
                        ? (String) param.args[3]
                        : null;
                    String msg = "[SmsAlert] type=WAP_PUSH_DISPATCH blocked=true from=" + addr + " pduLen=" + len;
                    XposedBridge.log(msg);
                    writeLog(c, msg);
                    if (c.alertNotify) {
                        notifyWapDispatch(c, param.thisObject, addr, pdu);
                    }
                    param.setResult(smsNackResult(c));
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
                        if ((!c.callNullstate && !c.netBlock2g) || param.args.length < 2 || param.args[1] == null) {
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
                        Object phone = XposedHelpers.getObjectField(param.thisObject, "mPhone");
                        if (phone == null) {
                            return;
                        }

                        if (c.callNullstate && isCsTech(tech)) {
                            Object oldSs = XposedHelpers.getObjectField(param.thisObject, "mSS");
                            if (oldSs != null && (isLteRat(voiceRat(oldSs)) || isLteRat(dataRat(oldSs))) && !callBusy(phone)) {
                                bounce(c, phoneId(phone), getRil(phone), phone, cl);
                                return;
                            }
                        }

                        if (c.netBlock2g && is2g(tech) && !callBusy(phone)) {
                            enforceNo2g(c, phone, tech, cl);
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
                        if (!c.callNullstate && !c.netBlock2g) {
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

                        if (c.callNullstate && (ov != nv || od != nd)) {
                            boolean wasLte = isLteRat(ov) || isLteRat(od);
                            boolean nowCs = isCsRat(nv) || isCsRat(nd);
                            boolean stillLte = isLteRat(nv) || isLteRat(nd);

                            if (wasLte && nowCs && !stillLte && !callBusy(phone)) {
                                bounce(c, phoneId(phone), getRil(phone), phone, cl);
                                return;
                            }
                        }

                        if (c.netBlock2g && (is2g(nv) || is2g(nd)) && !callBusy(phone)) {
                            enforceNo2g(c, phone, is2g(nv) ? nv : nd, cl);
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

    private void hookBlock2g(ClassLoader cl) {
        Class<?> ril = XposedHelpers.findClassIfExists("com.android.internal.telephony.RIL", cl);
        if (ril != null) {
            XposedBridge.hookAllMethods(ril, "setAllowedNetworkTypesBitmap", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Cfg c = readCfg();
                    if (!c.netBlock2g || param.args.length == 0 || !(param.args[0] instanceof Number)) {
                        return;
                    }
                    int cur = ((Number) param.args[0]).intValue();
                    int next = strip2g(cur, cl);
                    if (next != cur) {
                        writeLog(c, "strip2g ril raf=" + cur + "->" + next);
                        param.args[0] = next;
                    }
                }
            });

            XposedBridge.hookAllMethods(ril, "setPreferredNetworkType", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Cfg c = readCfg();
                    if (!c.netBlock2g || param.args.length == 0 || !(param.args[0] instanceof Number)) {
                        return;
                    }
                    int mode = ((Number) param.args[0]).intValue();
                    int raf = rafFromMode(cl, mode);
                    int nextRaf = strip2g(raf, cl);
                    if (nextRaf != raf) {
                        int nextMode = modeFromRaf(cl, nextRaf);
                        writeLog(c, "strip2g ril mode=" + mode + "->" + nextMode);
                        param.args[0] = nextMode;
                    }
                }
            });
        }

        Class<?> phoneCls = XposedHelpers.findClassIfExists("com.android.internal.telephony.Phone", cl);
        if (phoneCls != null) {
            XposedBridge.hookAllMethods(phoneCls, "setAllowedNetworkTypes", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Cfg c = readCfg();
                    if (!c.netBlock2g || param.args.length < 2 || !(param.args[1] instanceof Number)) {
                        return;
                    }
                    long cur = ((Number) param.args[1]).longValue();
                    long next = strip2gLong(cur, cl);
                    if (next != cur) {
                        writeLog(c, "strip2g phone raf=" + cur + "->" + next);
                        param.args[1] = next;
                    }
                }
            });

            XposedBridge.hookAllMethods(phoneCls, "setPreferredNetworkType", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Cfg c = readCfg();
                    if (!c.netBlock2g || param.args.length == 0 || !(param.args[0] instanceof Number)) {
                        return;
                    }
                    int mode = ((Number) param.args[0]).intValue();
                    int raf = rafFromMode(cl, mode);
                    int nextRaf = strip2g(raf, cl);
                    if (nextRaf != raf) {
                        int nextMode = modeFromRaf(cl, nextRaf);
                        writeLog(c, "strip2g phone mode=" + mode + "->" + nextMode);
                        param.args[0] = nextMode;
                    }
                }
            });
        }
    }

    private void hookCarrierConfig(ClassLoader cl) {
        Class<?> loader = XposedHelpers.findClassIfExists("com.android.phone.CarrierConfigLoader", cl);
        if (loader == null) {
            return;
        }

        XC_MethodHook cfgHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Object res = param.getResult();
                if (!(res instanceof PersistableBundle)) {
                    return;
                }
                Cfg c = readCfg();
                if (!c.netBlockSupl && !c.imsBlockUce && !c.netBlockEapSim) {
                    return;
                }

                PersistableBundle b = new PersistableBundle((PersistableBundle) res);

                if (c.netBlockSupl) {
                    b.putString("gps.supl_host", "");
                    b.putString("gps.supl_port", "0");
                    b.putString("gps.supl_mode", "0");
                    b.putString("gps.supl_es", "0");
                    b.putString("gps.use_emergency_pdn_for_emergency_supl", "0");
                    b.putString("gps.lpp_profile", "0");
                    b.putString("gps.a_glonass_pos_protocol_select", "0");
                    b.putBoolean("gps.persist_lpp_mode_bool", false);
                    b.putBoolean("nullstate.alert_notify", c.alertNotify);
                }

                if (c.imsBlockUce) {
                    b.putBoolean("use_rcs_presence_bool", false);
                    b.putBoolean("use_rcs_sip_options_bool", false);
                    b.putBoolean("use_acs_for_rcs_bool", false);
                    b.putBoolean("ims.enable_presence_publish_bool", false);
                    b.putBoolean("ims.enable_presence_capability_exchange_bool", false);
                    b.putBoolean("ims.enable_presence_group_subscribe_bool", false);
                    b.putBoolean("ims.rcs_bulk_capability_exchange_bool", false);
                }

                if (c.netBlockEapSim) {
                    b.putStringArray("carrier_wifi_string_array", new String[0]);
                    b.putInt("imsi_key_availability_int", 0);
                    b.putString("imsi_key_download_url_string", "");
                    b.putBoolean("enable_eap_method_prefix_bool", false);
                }

                param.setResult(b);
            }
        };

        XposedBridge.hookAllMethods(loader, "getConfigForSubId", cfgHook);
        XposedBridge.hookAllMethods(loader, "getConfigForSubIdWithFeature", cfgHook);
        XposedBridge.hookAllMethods(loader, "getConfigSubsetForSubIdWithFeature", cfgHook);
        XposedBridge.hookAllMethods(loader, "getConfigByComponentForSubId", cfgHook);
    }

    private void hookPrivacy(ClassLoader cl) {
        Class<?> uce = XposedHelpers.findClassIfExists("com.android.ims.rcs.uce.UceController", cl);
        if (uce != null) {
            XC_MethodHook blockUce = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Cfg c = readCfg();
                    if (!c.imsBlockUce) {
                        return;
                    }
                    String method = param.method.getName();
                    writeLog(c, "uce blocked=" + method);
                    if (c.alertNotify) {
                        notifyUceBlocked(c, param.thisObject, "UCE", method);
                    }
                    param.setResult(null);
                }
            };
            XposedBridge.hookAllMethods(uce, "requestCapabilities", blockUce);
            XposedBridge.hookAllMethods(uce, "requestAvailability", blockUce);
            XposedBridge.hookAllMethods(uce, "onRequestPublishCapabilitiesFromService", blockUce);
        }

        Class<?> pub = XposedHelpers.findClassIfExists("com.android.ims.rcs.uce.presence.publish.PublishControllerImpl", cl);
        if (pub != null) {
            XC_MethodHook blockPub = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Cfg c = readCfg();
                    if (!c.imsBlockUce) {
                        return;
                    }
                    String method = param.method.getName();
                    writeLog(c, "publish blocked=" + method);
                    if (c.alertNotify) {
                        notifyUceBlocked(c, param.thisObject, "IMS_PUBLISH", method);
                    }
                    param.setResult(null);
                }
            };
            XposedBridge.hookAllMethods(pub, "requestPublishCapabilitiesFromService", blockPub);
            XposedBridge.hookAllMethods(pub, "publish", blockPub);
        }

        Class<?> rcsUce = XposedHelpers.findClassIfExists("android.telephony.ims.RcsUceAdapter", cl);
        if (rcsUce != null) {
            XposedBridge.hookAllMethods(rcsUce, "isUceSettingEnabled", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (readCfg().imsBlockUce) {
                        param.setResult(false);
                    }
                }
            });
        }

        Class<?> pim = XposedHelpers.findClassIfExists("com.android.phone.PhoneInterfaceManager", cl);
        if (pim != null) {
            XposedBridge.hookAllMethods(pim, "getIccAuthentication", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Cfg c = readCfg();
                    if (!c.netBlockEapSim) {
                        return;
                    }
                    int appType = -1;
                    int authType = -1;
                    if (param.args.length >= 4 && param.args[1] instanceof Integer && param.args[2] instanceof Integer) {
                        appType = (Integer) param.args[1];
                        authType = (Integer) param.args[2];
                    } else if (param.args.length >= 3 && param.args[0] instanceof Integer && param.args[1] instanceof Integer) {
                        appType = (Integer) param.args[0];
                        authType = (Integer) param.args[1];
                    }
                    if (appType != APPTYPE_ISIM && (authType == AUTHTYPE_EAP_SIM || authType == AUTHTYPE_EAP_AKA)) {
                        int uid = Binder.getCallingUid();
                        writeLog(c, "eap_sim blocked app=" + appType + " auth=" + authType + " uid=" + uid);
                        if (c.alertNotify) {
                            notifyEapBlocked(c, param.thisObject, appType, authType, uid);
                        }
                        param.setResult(null);
                    }
                }
            });
        }
    }

    private void hookDataPdn(ClassLoader cl) {
        Class<?> dsm = XposedHelpers.findClassIfExists("com.android.internal.telephony.data.DataServiceManager", cl);
        if (dsm == null) {
            dsm = XposedHelpers.findClassIfExists("com.android.internal.telephony.dataconnection.DataServiceManager", cl);
        }
        if (dsm == null) {
            return;
        }

        XposedBridge.hookAllMethods(dsm, "setupDataCall", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Cfg c = readCfg();
                int mask = pdnBlockMask(c);
                if (mask == 0 || param.args == null) {
                    return;
                }

                Object dp = findArgByClassSuffix(param.args, "DataProfile");
                if (dp == null) {
                    return;
                }

                int types = dataProfileTypes(dp);
                if (types == 0 || (types & (APN_TYPE_DEFAULT | APN_TYPE_IMS)) != 0) {
                    return;
                }

                int hit = types & mask;
                if (hit == 0) {
                    return;
                }

                Object phone = fieldObj(param.thisObject, "mPhone");
                int sim = phoneId(phone);
                String kind = pdnTypeNames(hit);
                String apn = dataProfileApn(dp);
                writeLog(c, "pdn blocked sim=" + sim + " type=" + kind + " apn=" + apn + " mask=0x" + Integer.toHexString(types));
                if (c.alertNotify) {
                    notifyPdnBlocked(c, phone, sim, kind, apn, types);
                }

                Message cb = findMessageArg(param.args);
                failDataSetup(param.thisObject, cb);
                param.setResult(null);
            }
        });
    }

    private void hookImsUtUssd(ClassLoader cl) {
        Class<?> imsUt = XposedHelpers.findClassIfExists("com.android.ims.ImsUt", cl);
        if (imsUt != null) {
            XC_MethodHook utHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Cfg c = readCfg();
                    if (!c.imsBlockUt) {
                        return;
                    }
                    String method = param.method.getName();
                    writeLog(c, "ims_ut blocked=" + method);
                    if (c.alertNotify) {
                        notifyUtBlocked(c, param.thisObject, "IMS_UT", method, null);
                    }
                    Message cb = findMessageArg(param.args);
                    failUtMsg(param.thisObject, cb, cl);
                    param.setResult(null);
                }
            };
            String[] utMethods = {
                "queryCallForward",
                "updateCallForward",
                "queryCallBarring",
                "queryCallBarringForServiceClass",
                "updateCallBarring",
                "updateCallBarringForServiceClass",
                "queryCallWaiting",
                "updateCallWaiting",
                "queryCLIR",
                "updateCLIR",
                "queryCLIP",
                "updateCLIP",
                "queryCOLR",
                "updateCOLR",
                "queryCOLP",
                "updateCOLP",
                "transact"
            };
            for (String m : utMethods) {
                XposedBridge.hookAllMethods(imsUt, m, utHook);
            }
        }

        Class<?> mmListener = XposedHelpers.findClassIfExists(
            "com.android.internal.telephony.imsphone.ImsPhoneCallTracker$MmTelFeatureListener",
            cl
        );
        if (mmListener != null) {
            XposedBridge.hookAllMethods(mmListener, "processIncomingCall", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Cfg c = readCfg();
                    if (param.args == null || param.args.length == 0) {
                        return;
                    }
                    Bundle extras = findBundleArg(param.args);
                    if (isUssdExtras(extras, cl)) {
                        if (!c.imsBlockUssd) {
                            return;
                        }
                        Object session = param.args[0];
                        rejectImsSession(session, IMS_CODE_USER_DECLINE);
                        Object tracker = fieldObj(param.thisObject, "this$0");
                        Object phone = fieldObj(tracker, "mPhone");
                        int sim = phoneId(phone);
                        writeLog(c, "ims_ussd blocked sim=" + sim + " path=SIP");
                        if (c.alertNotify) {
                            notifyUssdBlocked(c, phone, sim, "IMS_SIP", -1, null);
                        }
                        param.setResult(null);
                        return;
                    }

                    if (!c.callVolteNullstate || c.callVolteRejectCode <= 0 || isUnknownCallExtras(extras, cl)) {
                        return;
                    }
                    Object session = param.args[0];
                    Object tracker = fieldObj(param.thisObject, "this$0");
                    Object phone = fieldObj(tracker, "mPhone");
                    int sim = phoneId(phone);
                    String num = sessionAddress(session);
                    rejectImsSession(session, c.callVolteRejectCode);
                    writeLog(c, "volte_reject sim=" + sim + " code=" + c.callVolteRejectCode + " num=" + (num != null ? num : "unknown"));
                    if (c.callNotify) {
                        notifyVolteBlocked(c, phone, sim, num);
                    }
                    param.setResult(null);
                }
            });
        }

        XC_MethodHook ussdHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Cfg c = readCfg();
                if (!c.imsBlockUssd) {
                    return;
                }
                int mode = param.args != null && param.args.length > 0 && param.args[0] instanceof Integer
                    ? (Integer) param.args[0]
                    : -1;
                String text = param.args != null && param.args.length > 1 && param.args[1] instanceof String
                    ? (String) param.args[1]
                    : null;
                int sim = phoneId(param.thisObject);
                String path = param.thisObject.getClass().getSimpleName();
                writeLog(c, "ussd blocked sim=" + sim + " path=" + path + " mode=" + mode);
                if (mode == USSD_MODE_REQUEST) {
                    cancelIncomingUssd(param.thisObject);
                }
                if (c.alertNotify) {
                    notifyUssdBlocked(c, param.thisObject, sim, path, mode, text);
                }
                param.setResult(null);
            }
        };

        Class<?> imsPhone = XposedHelpers.findClassIfExists("com.android.internal.telephony.imsphone.ImsPhone", cl);
        if (imsPhone != null) {
            XposedBridge.hookAllMethods(imsPhone, "onIncomingUSSD", ussdHook);
        }

        Class<?> gsmPhone = XposedHelpers.findClassIfExists("com.android.internal.telephony.GsmCdmaPhone", cl);
        if (gsmPhone != null) {
            XposedBridge.hookAllMethods(gsmPhone, "onIncomingUSSD", ussdHook);
        }
    }

    private void hookCellBroadcast(ClassLoader cl) {
        Class<?> cbMgr = XposedHelpers.findClassIfExists("com.android.internal.telephony.CellBroadcastServiceManager", cl);
        if (cbMgr != null) {
            XC_MethodHook cbHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Cfg c = readCfg();
                    if (!c.smsBlockCb) {
                        return;
                    }
                    Object phone = fieldObj(param.thisObject, "mPhone");
                    int sim = phoneId(phone);
                    byte[] pdu = param.args != null && param.args.length > 0 ? cbPduFromMsg(param.args[0]) : null;
                    int msgId = cbMsgId(pdu);
                    int serial = cbSerial(pdu);
                    int dcs = cbDcs(pdu);
                    int len = pdu != null ? pdu.length : 0;
                    String method = param.method.getName();
                    String msg = "[CbAlert] method=" + method
                        + " sim=" + sim
                        + " msgId=" + msgId
                        + " serial=0x" + Integer.toHexString(serial)
                        + " dcs=0x" + Integer.toHexString(dcs)
                        + " pduLen=" + len;
                    XposedBridge.log(msg);
                    writeLog(c, msg);
                    if (c.alertNotify) {
                        notifyCbBlocked(c, param.thisObject, phone, sim, method, msgId, serial, dcs, pdu);
                    }
                    param.setResult(null);
                }
            };
            XposedBridge.hookAllMethods(cbMgr, "sendGsmMessageToHandler", cbHook);
            XposedBridge.hookAllMethods(cbMgr, "sendMessageToHandler", cbHook);
            XposedBridge.hookAllMethods(cbMgr, "sendCdmaMessageToHandler", cbHook);
            XposedBridge.hookAllMethods(cbMgr, "sendCdmaScpMessageToHandler", cbHook);
        }

        Class<?> legacyCb = XposedHelpers.findClassIfExists("com.android.internal.telephony.gsm.GsmCellBroadcastHandler", cl);
        if (legacyCb != null) {
            XposedBridge.hookAllMethods(legacyCb, "handleSmsMessage", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Cfg c = readCfg();
                    if (!c.smsBlockCb) {
                        return;
                    }
                    Object phone = fieldObj(param.thisObject, "mPhone");
                    int sim = phoneId(phone);
                    byte[] pdu = param.args != null && param.args.length > 0 ? cbPduFromMsg(param.args[0]) : null;
                    int msgId = cbMsgId(pdu);
                    int serial = cbSerial(pdu);
                    int dcs = cbDcs(pdu);
                    String msg = "[CbAlert] method=legacy sim=" + sim + " msgId=" + msgId + " pduLen=" + (pdu != null ? pdu.length : 0);
                    XposedBridge.log(msg);
                    writeLog(c, msg);
                    if (c.alertNotify) {
                        notifyCbBlocked(c, param.thisObject, phone, sim, "LEGACY_CB", msgId, serial, dcs, pdu);
                    }
                    param.setResult(false);
                }
            });
        }

        Class<?> ril = XposedHelpers.findClassIfExists("com.android.internal.telephony.RIL", cl);
        if (ril != null) {
            XposedBridge.hookAllMethods(ril, "setGsmBroadcastActivation", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (readCfg().smsBlockCb && param.args != null && param.args.length > 0 && Boolean.TRUE.equals(param.args[0])) {
                        param.args[0] = false;
                    }
                }
            });
        }
    }

    private void hookStk(ClassLoader cl) {
        Class<?> cat = XposedHelpers.findClassIfExists("com.android.internal.telephony.cat.CatService", cl);
        if (cat == null) {
            return;
        }

        XposedBridge.hookAllMethods(cat, "handleCommand", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Cfg c = readCfg();
                if (!c.simBlockStkBip && !c.simBlockStkLoc && !c.simBlockStkSms) {
                    return;
                }
                if (param.args == null || param.args.length == 0 || param.args[0] == null) {
                    return;
                }
                Object cmdParams = param.args[0];
                Object cmdType;
                try {
                    cmdType = XposedHelpers.callMethod(cmdParams, "getCommandType");
                } catch (Throwable ignored) {
                    return;
                }
                if (cmdType == null) {
                    return;
                }
                String cmdName = cmdType.toString();
                if (!shouldBlockStk(cmdName, c)) {
                    return;
                }

                boolean proactive = param.args.length > 1 && Boolean.TRUE.equals(param.args[1]);
                Object cmdDet = fieldObj(cmdParams, "mCmdDet");
                int qual = intField(cmdDet, "commandQualifier", -1);
                int sim = intField(param.thisObject, "mSlotId", 0);

                String msg = "[StkAlert] sim=" + sim
                    + " cmd=" + cmdName
                    + " proactive=" + proactive
                    + " qual=0x" + Integer.toHexString(qual & 0xff);
                XposedBridge.log(msg);
                writeLog(c, msg);

                if (proactive) {
                    rejectStkCommand(param.thisObject, cmdDet, cl);
                }
                if (c.alertNotify) {
                    notifyStkBlocked(c, param.thisObject, sim, cmdName, proactive, qual);
                }
                param.setResult(null);
            }
        });
    }

    private void hookSystemGnss(ClassLoader cl) {
        Class<?> ccm = XposedHelpers.findClassIfExists("android.telephony.CarrierConfigManager", cl);
        if (ccm != null) {
            XC_MethodHook syncHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object res = param.getResult();
                    if (res instanceof PersistableBundle) {
                        PersistableBundle b = (PersistableBundle) res;
                        if (b.containsKey("gps.supl_mode") && b.containsKey("gps.supl_host")) {
                            suplBlockedFlag = "0".equals(b.getString("gps.supl_mode"))
                                && "".equals(b.getString("gps.supl_host"));
                        }
                        if (b.containsKey("nullstate.alert_notify")) {
                            alertNotifyFlag = b.getBoolean("nullstate.alert_notify", true);
                        }
                    }
                }
            };
            XposedBridge.hookAllMethods(ccm, "getConfigForSubId", syncHook);
            XposedBridge.hookAllMethods(ccm, "getConfigByComponentForSubId", syncHook);
        }

        Class<?> ni = XposedHelpers.findClassIfExists("com.android.internal.location.GpsNetInitiatedHandler", cl);
        if (ni != null) {
            XposedBridge.hookAllMethods(ni, "handleNiNotification", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!isSuplBlocked()) {
                        return;
                    }
                    XposedBridge.log("[GnssAlert] blocked MT-LR NI notification");
                    if (isAlertNotify()) {
                        Object notifObj = param.args.length > 0 ? param.args[0] : null;
                        notifyNiBlocked(param.thisObject, notifObj);
                    }
                    param.setResult(null);
                }
            });
        }

        Class<?> agps = XposedHelpers.findClassIfExists("com.android.server.location.gnss.GnssNetworkConnectivityHandler", cl);
        if (agps != null) {
            XposedBridge.hookAllMethods(agps, "onReportAGpsStatus", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (isSuplBlocked()) {
                        param.setResult(null);
                    }
                }
            });
        }

        Class<?> gnssCfg = XposedHelpers.findClassIfExists("com.android.server.location.gnss.GnssConfiguration", cl);
        if (gnssCfg != null) {
            XposedBridge.hookAllMethods(gnssCfg, "getSuplHost", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (isSuplBlocked()) {
                        param.setResult("");
                    }
                }
            });

            XC_MethodHook zeroHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (isSuplBlocked()) {
                        param.setResult(0);
                    }
                }
            };
            XposedBridge.hookAllMethods(gnssCfg, "getSuplPort", zeroHook);
            XposedBridge.hookAllMethods(gnssCfg, "getSuplMode", zeroHook);
            XposedBridge.hookAllMethods(gnssCfg, "getSuplEs", zeroHook);
            XposedBridge.hookAllMethods(gnssCfg, "getLppProfile", zeroHook);

            XposedBridge.hookAllMethods(gnssCfg, "isLongTermPsdsServerConfigured", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (isSuplBlocked()) {
                        param.setResult(false);
                    }
                }
            });
        }
    }

    private static boolean isSuplBlocked() {
        return readCfg().netBlockSupl || suplBlockedFlag;
    }

    private static boolean isAlertNotify() {
        return readCfg().alertNotify && alertNotifyFlag;
    }

    private static boolean shouldNotifySms(String type, Cfg c) {
        if ("CLASS_0".equals(type)) {
            return c.smsNotifyClass0;
        }
        return c.alertNotify;
    }

    private static int smsNackResult(Cfg c) {
        return c.smsNackOom ? RESULT_OUT_OF_MEMORY : RESULT_GENERIC_ERROR;
    }

    private static int gsmNackCause(Cfg c) {
        return c.smsNackOom ? GSM_CAUSE_MEM_EXCEEDED : GSM_CAUSE_UNSPECIFIED;
    }

    private synchronized Handler handler() {
        if (mainHandler == null) {
            mainHandler = new Handler(Looper.getMainLooper());
        }
        return mainHandler;
    }

    private synchronized void enforceNo2g(Cfg c, Object phone, int tech, ClassLoader cl) {
        int sim = phoneId(phone);
        if (Boolean.TRUE.equals(bouncing.get(sim))) {
            return;
        }
        long now = System.currentTimeMillis();
        Long prev = last2gStrip.get(sim);
        if (prev != null && (now - prev) < 10000L) {
            return;
        }
        int cur = effectiveRaf(phone);
        if (cur == 0) {
            return;
        }
        int next = strip2g(cur, cl);
        if (next == cur) {
            return;
        }
        last2gStrip.put(sim, now);
        writeLog(c, "enforce_no2g sim=" + sim + " tech=" + tech + " raf=" + cur + "->" + next);
        setNetMode(c, getRil(phone), phone, next, modeFromRaf(cl, next), "no2g");
        if (c.alertNotify) {
            notify2gBlocked(c, phone, sim, tech, cur, next);
        }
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
        int lteRetries = c.callRetryDelayMs > 0L ? 2 : 0;
        setNetModeRetry(c, sim, now, true, ril, phone, lteRaf, MODE_LTE_ONLY, "lte", lteRetries, c.callRetryDelayMs);

        if (c.callNotify) {
            notifyBlocked(c, phone, sim, null, false);
        }

        handler().postDelayed(() -> {
            Cfg latest = readCfg();
            int targetRaf = latest.netBlock2g ? strip2g(origRaf, cl) : origRaf;
            int restoreMode = modeFromRaf(cl, targetRaf);
            writeLog(latest, "restore sim=" + sim + " raf=" + targetRaf);
            bouncing.put(sim, false);
            int restoreRetries = latest.callRetryDelayMs > 0L ? 2 : 0;
            setNetModeRetry(latest, sim, now, false, ril, phone, targetRaf, restoreMode, "restore", restoreRetries, latest.callRetryDelayMs);
        }, c.callReturnDelayMs);
    }

    private boolean isBounceState(int sim, long bounceTs, boolean expectBouncing) {
        return Long.valueOf(bounceTs).equals(lastBounce.get(sim))
            && expectBouncing == Boolean.TRUE.equals(bouncing.get(sim));
    }

    private void setNetModeRetry(
        Cfg c,
        int sim,
        long bounceTs,
        boolean expectBouncing,
        Object ril,
        Object phone,
        int raf,
        int legacyMode,
        String tag,
        int retriesLeft,
        long retryDelayMs
    ) {
        Message cb = null;
        if (retriesLeft > 0 && retryDelayMs > 0L) {
            Handler h = new Handler(Looper.getMainLooper(), msg -> {
                try {
                    Object ar = msg.obj;
                    Object ex = ar != null ? XposedHelpers.getObjectField(ar, "exception") : null;
                    writeLog(c, "reply " + tag + ":" + raf + " " + (ex == null ? "ok" : "err=" + ex));
                    if (isDeviceInUse(ex) && isBounceState(sim, bounceTs, expectBouncing)) {
                        handler().postDelayed(() -> {
                            if (!isBounceState(sim, bounceTs, expectBouncing)) {
                                return;
                            }
                            Cfg latest = readCfg();
                            setNetModeRetry(
                                latest,
                                sim,
                                bounceTs,
                                expectBouncing,
                                ril,
                                phone,
                                raf,
                                legacyMode,
                                tag,
                                retriesLeft - 1,
                                retryDelayMs
                            );
                        }, retryDelayMs);
                    }
                } catch (Throwable ignored) {
                }
                return true;
            });
            cb = Message.obtain(h);
        } else if (c.debugLog) {
            cb = replyMsg(c, tag + ":" + raf);
        }
        setNetMode(c, ril, phone, raf, legacyMode, tag, cb);
    }

    private void setNetMode(Cfg c, Object ril, Object phone, int raf, int legacyMode, String tag) {
        Message cb = c.debugLog ? replyMsg(c, tag + ":" + raf) : null;
        setNetMode(c, ril, phone, raf, legacyMode, tag, cb);
    }

    private void setNetMode(Cfg c, Object ril, Object phone, int raf, int legacyMode, String tag, Message cb) {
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

    private static boolean isDeviceInUse(Object ex) {
        if (ex == null) {
            return false;
        }
        String s = ex.toString();
        return s != null && s.contains("DEVICE_IN_USE");
    }

    private void postDetailNotif(Cfg c, Context ctx, String title, String summary, String detail) {
        if (ctx == null) {
            return;
        }
        long token = Binder.clearCallingIdentity();
        try {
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

            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(ctx, NOTIF_CHANNEL)
                : new Notification.Builder(ctx);

            Notification n = b
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(title)
                .setContentText(summary)
                .setStyle(new Notification.BigTextStyle().bigText(detail))
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .setAutoCancel(true)
                .build();

            int id = (int) (System.nanoTime() & 0x7fffffff);
            nm.notify(id, n);
        } catch (Throwable t) {
            writeLog(c, "detailNotif err=" + t.getMessage());
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private void notifySmsAlert(Cfg c, Object handlerObj, String type, String path, SmsMessage sms) {
        try {
            Object phone = fieldObj(handlerObj, "mPhone");
            Context ctx = ctxFromField(handlerObj, "mContext");
            if (ctx == null) {
                ctx = ctxFromPhone(phone);
            }
            if (ctx == null) {
                ctx = phoneCtx;
            }

            int sim = phoneId(phone);
            String from = sms.getOriginatingAddress();
            if (from == null || from.isEmpty()) {
                from = "unknown";
            }
            String smsc = sms.getServiceCenterAddress();
            if (smsc == null || smsc.isEmpty()) {
                smsc = "unknown";
            }
            String body = sms.getMessageBody();
            if (body == null) {
                body = "";
            }
            int port = getDestPort(sms);
            byte[] pdu = sms.getPdu();
            int pduLen = pdu != null ? pdu.length : 0;
            long ts = sms.getTimestampMillis();
            String timeStr = formatTime(ts > 0 ? ts : System.currentTimeMillis());

            String title = type + " Blocked (SIM " + (sim + 1) + ")";
            String summary = body.isEmpty() ? ("From " + from + " (" + path + ")") : (from + ": " + body);
            StringBuilder detail = new StringBuilder();
            detail.append("Type: ").append(type)
                .append("\nFrom: ").append(from)
                .append("\nSMSC: ").append(smsc)
                .append("\nPath: ").append(path)
                .append("\nTime: ").append(timeStr)
                .append("\nPID: 0x").append(Integer.toHexString(sms.getProtocolIdentifier()))
                .append(" | Class: ").append(sms.getMessageClass())
                .append(" | Port: ").append(port)
                .append(" | PDU: ").append(pduLen).append("B");
            if (!body.isEmpty()) {
                detail.append("\nBody: ").append(body);
            } else {
                detail.append("\nHex: ").append(hexHead(pdu, 32));
            }

            postDetailNotif(c, ctx, title, summary, detail.toString());
        } catch (Throwable t) {
            writeLog(c, "notifySmsAlert err=" + t.getMessage());
        }
    }

    private void notifyWapDispatch(Cfg c, Object wapObj, String addr, byte[] pdu) {
        try {
            Context ctx = ctxFromField(wapObj, "mContext");
            if (ctx == null) {
                ctx = phoneCtx;
            }
            String from = (addr != null && !addr.isEmpty()) ? addr : "unknown";
            int len = pdu != null ? pdu.length : 0;
            String title = "WAP_PUSH Blocked";
            String summary = "From " + from + " (" + len + "B)";
            String detail = "Type: WAP_PUSH_DISPATCH"
                + "\nFrom: " + from
                + "\nTime: " + formatTime(System.currentTimeMillis())
                + "\nPDU: " + len + "B"
                + "\nHex: " + hexHead(pdu, 32);
            postDetailNotif(c, ctx, title, summary, detail);
        } catch (Throwable t) {
            writeLog(c, "notifyWap err=" + t.getMessage());
        }
    }

    private void notify2gBlocked(Cfg c, Object phone, int sim, int tech, int curRaf, int nextRaf) {
        try {
            Context ctx = ctxFromPhone(phone);
            if (ctx == null) {
                ctx = phoneCtx;
            }
            String tn = techName(tech);
            String title = "2G Downgrade Blocked (SIM " + (sim + 1) + ")";
            String summary = "Rejected " + tn + " fallback";
            String detail = "Type: 2G_DOWNGRADE"
                + "\nSIM: " + (sim + 1)
                + "\nDetected: " + tn + " (" + tech + ")"
                + "\nRAF: 0x" + Integer.toHexString(curRaf) + " -> 0x" + Integer.toHexString(nextRaf)
                + "\nTime: " + formatTime(System.currentTimeMillis());
            postDetailNotif(c, ctx, title, summary, detail);
        } catch (Throwable t) {
            writeLog(c, "notify2g err=" + t.getMessage());
        }
    }

    private void notifyEapBlocked(Cfg c, Object pimObj, int appType, int authType, int uid) {
        try {
            long now = System.currentTimeMillis();
            Long prev = lastEapNotif.get(authType);
            if (prev != null && (now - prev) < 5000L) {
                return;
            }
            lastEapNotif.put(authType, now);

            Context ctx = ctxFromField(pimObj, "mApp");
            if (ctx == null) {
                ctx = phoneCtx;
            }
            String kind = authType == AUTHTYPE_EAP_SIM ? "EAP-SIM" : "EAP-AKA";
            String title = kind + " Auth Blocked";
            String summary = "Denied SIM auth for UID " + uid;
            String detail = "Type: EAP_SIM_AUTH"
                + "\nAuth: " + kind + " (" + authType + ")"
                + "\nAppType: " + appType
                + "\nCaller UID: " + uid
                + "\nTime: " + formatTime(now);
            postDetailNotif(c, ctx, title, summary, detail);
        } catch (Throwable t) {
            writeLog(c, "notifyEap err=" + t.getMessage());
        }
    }

    private void notifyUceBlocked(Cfg c, Object obj, String kind, String method) {
        try {
            long now = System.currentTimeMillis();
            String key = kind + ":" + method;
            Long prev = lastUceNotif.get(key);
            if (prev != null && (now - prev) < 60000L) {
                return;
            }
            lastUceNotif.put(key, now);

            Context ctx = ctxFromField(obj, "mContext");
            if (ctx == null) {
                ctx = phoneCtx;
            }
            String title = kind + " Probe Blocked";
            String summary = "Blocked " + method;
            String detail = "Type: " + kind
                + "\nMethod: " + method
                + "\nTime: " + formatTime(now);
            postDetailNotif(c, ctx, title, summary, detail);
        } catch (Throwable t) {
            writeLog(c, "notifyUce err=" + t.getMessage());
        }
    }

    private void notifyPdnBlocked(Cfg c, Object phone, int sim, String kind, String apn, int types) {
        try {
            long now = System.currentTimeMillis();
            String key = sim + ":" + kind + ":" + apn;
            Long prev = lastPdnNotif.get(key);
            if (prev != null && (now - prev) < 15000L) {
                return;
            }
            lastPdnNotif.put(key, now);

            Context ctx = ctxFromPhone(phone);
            if (ctx == null) {
                ctx = phoneCtx;
            }
            String title = "PDN Blocked (SIM " + (sim + 1) + ")";
            String summary = "Denied " + kind + " (" + apn + ")";
            String detail = "Type: DATA_PDN"
                + "\nSIM: " + (sim + 1)
                + "\nPDN: " + kind
                + "\nAPN: " + apn
                + "\nMask: 0x" + Integer.toHexString(types)
                + "\nTime: " + formatTime(now);
            postDetailNotif(c, ctx, title, summary, detail);
        } catch (Throwable t) {
            writeLog(c, "notifyPdn err=" + t.getMessage());
        }
    }

    private void notifyUtBlocked(Cfg c, Object obj, String kind, String method, String extra) {
        try {
            long now = System.currentTimeMillis();
            String key = kind + ":" + method;
            Long prev = lastUtNotif.get(key);
            if (prev != null && (now - prev) < 10000L) {
                return;
            }
            lastUtNotif.put(key, now);

            Context ctx = ctxFromField(obj, "mContext");
            if (ctx == null) {
                ctx = phoneCtx;
            }
            String title = kind + " Blocked";
            String summary = "Denied " + method;
            StringBuilder detail = new StringBuilder();
            detail.append("Type: ").append(kind)
                .append("\nMethod: ").append(method)
                .append("\nTime: ").append(formatTime(now));
            if (extra != null && !extra.isEmpty()) {
                detail.append("\nInfo: ").append(extra);
            }
            postDetailNotif(c, ctx, title, summary, detail.toString());
        } catch (Throwable t) {
            writeLog(c, "notifyUt err=" + t.getMessage());
        }
    }

    private void notifyUssdBlocked(Cfg c, Object phone, int sim, String path, int mode, String text) {
        try {
            Context ctx = ctxFromPhone(defaultPhone(phone));
            if (ctx == null) {
                ctx = phoneCtx;
            }
            String title = "USSD Blocked (SIM " + (sim + 1) + ")";
            String summary = (text != null && !text.isEmpty()) ? text : ("Dropped incoming USSD (" + path + ")");
            StringBuilder detail = new StringBuilder();
            detail.append("Type: INCOMING_USSD")
                .append("\nSIM: ").append(sim + 1)
                .append("\nPath: ").append(path)
                .append("\nMode: ").append(mode)
                .append("\nTime: ").append(formatTime(System.currentTimeMillis()));
            if (text != null && !text.isEmpty()) {
                detail.append("\nBody: ").append(text);
            }
            postDetailNotif(c, ctx, title, summary, detail.toString());
        } catch (Throwable t) {
            writeLog(c, "notifyUssd err=" + t.getMessage());
        }
    }

    private void notifyCbBlocked(
        Cfg c,
        Object mgrObj,
        Object phone,
        int sim,
        String method,
        int msgId,
        int serial,
        int dcs,
        byte[] pdu
    ) {
        try {
            long now = System.currentTimeMillis();
            int key = (sim << 16) | (msgId & 0xffff);
            Long prev = lastCbNotif.get(key);
            if (prev != null && (now - prev) < 5000L) {
                return;
            }
            lastCbNotif.put(key, now);

            Context ctx = ctxFromField(mgrObj, "mContext");
            if (ctx == null) {
                ctx = ctxFromPhone(phone);
            }
            if (ctx == null) {
                ctx = phoneCtx;
            }
            int len = pdu != null ? pdu.length : 0;
            String title = "CellBroadcast Blocked (SIM " + (sim + 1) + ")";
            String summary = "Channel " + msgId + " (" + len + "B)";
            String detail = "Type: CELL_BROADCAST"
                + "\nSIM: " + (sim + 1)
                + "\nPath: " + method
                + "\nChannel: " + msgId
                + "\nSerial: 0x" + Integer.toHexString(serial)
                + " | DCS: 0x" + Integer.toHexString(dcs)
                + "\nPDU: " + len + "B"
                + "\nHex: " + hexHead(pdu, 32)
                + "\nTime: " + formatTime(now);
            postDetailNotif(c, ctx, title, summary, detail);
        } catch (Throwable t) {
            writeLog(c, "notifyCb err=" + t.getMessage());
        }
    }

    private void notifyStkBlocked(Cfg c, Object catObj, int sim, String cmdName, boolean proactive, int qual) {
        try {
            long now = System.currentTimeMillis();
            String key = sim + ":" + cmdName + ":" + qual;
            Long prev = lastStkNotif.get(key);
            if (prev != null && (now - prev) < 10000L) {
                return;
            }
            lastStkNotif.put(key, now);

            Context ctx = ctxFromField(catObj, "mContext");
            if (ctx == null) {
                ctx = phoneCtx;
            }
            String title = "SIM STK Blocked (SIM " + (sim + 1) + ")";
            String summary = "Denied " + cmdName;
            String detail = "Type: SIM_STK"
                + "\nSIM: " + (sim + 1)
                + "\nCommand: " + cmdName
                + "\nProactive: " + proactive
                + "\nQualifier: 0x" + Integer.toHexString(qual & 0xff)
                + "\nTime: " + formatTime(now);
            postDetailNotif(c, ctx, title, summary, detail);
        } catch (Throwable t) {
            writeLog(c, "notifyStk err=" + t.getMessage());
        }
    }

    private void notifyNiBlocked(Object handlerObj, Object niObj) {
        try {
            Context ctx = ctxFromField(handlerObj, "mContext");
            int niType = -1;
            String req = null;
            String txt = null;
            boolean needNotify = false;
            boolean needVerify = false;
            boolean privacyOverride = false;

            if (niObj != null) {
                try {
                    niType = XposedHelpers.getIntField(niObj, "niType");
                } catch (Throwable ignored) {
                }
                Object r = fieldObj(niObj, "requestorId");
                if (r instanceof String) {
                    req = (String) r;
                }
                Object t = fieldObj(niObj, "text");
                if (t instanceof String) {
                    txt = (String) t;
                }
                try {
                    needNotify = XposedHelpers.getBooleanField(niObj, "needNotify");
                } catch (Throwable ignored) {
                }
                try {
                    needVerify = XposedHelpers.getBooleanField(niObj, "needVerify");
                } catch (Throwable ignored) {
                }
                try {
                    privacyOverride = XposedHelpers.getBooleanField(niObj, "privacyOverride");
                } catch (Throwable ignored) {
                }
            }

            String reqStr = (req != null && !req.isEmpty()) ? req : "unknown";
            String txtStr = (txt != null && !txt.isEmpty()) ? txt : "<none>";
            String title = "MT-LR Location Blocked";
            String summary = "Requestor: " + reqStr + " (" + niTypeName(niType) + ")";
            String detail = "Type: GNSS_MT_LR"
                + "\nNI Type: " + niTypeName(niType) + " (" + niType + ")"
                + "\nRequestor: " + reqStr
                + "\nText: " + txtStr
                + "\nFlags: notify=" + needNotify + " verify=" + needVerify + " override=" + privacyOverride
                + "\nTime: " + formatTime(System.currentTimeMillis());
            postDetailNotif(null, ctx, title, summary, detail);
        } catch (Throwable ignored) {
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
            Context ctx = ctxFromPhone(phone);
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
                next.smsNackOom = oomNackProp(p);
                next.smsDropAll = boolProp(p, "sms.drop_all", false);
                next.smsBlockSpecial = boolProp(p, "sms.block_special", true);
                next.smsBlockWapPush = boolProp(p, "sms.block_wap_push", true);
                next.smsBlockData = boolProp(p, "sms.block_data", false);
                next.smsBlockCb = boolProp(p, "sms.block_cb", false);
                next.smsNotifyClass0 = boolProp(p, "sms.notify_class0", true);
                next.alertNotify = boolProp(p, "alert.notify", true);
                next.callNullstate = boolProp(p, "call.nullstate", false);
                next.callVolteNullstate = boolProp(p, "call.volte_nullstate", false);
                next.callVolteRejectCode = intProp(p, "call.volte_reject_code", 0, 0, 9999);
                next.callNotify = boolProp(p, "call.notify", true);
                next.callReturnDelayMs = longProp(p, "call.return_delay_ms", 4000L, 500L, 30000L);
                next.callCooldownMs = longProp(p, "call.cooldown_ms", 8000L, 1000L, 60000L);
                next.callRetryDelayMs = longProp(p, "call.retry_delay_ms", 500L, 0L, 5000L);
                next.netBlock2g = boolProp(p, "net.block_2g", false);
                next.netBlockSupl = boolProp(p, "net.block_supl", false);
                next.netBlockEapSim = boolProp(p, "net.block_eap_sim", false);
                next.netBlockPdnSupl = boolProp(p, "net.block_pdn_supl", false);
                next.netBlockPdnXcap = boolProp(p, "net.block_pdn_xcap", false);
                next.netBlockPdnFota = boolProp(p, "net.block_pdn_fota", false);
                next.netBlockPdnCbs = boolProp(p, "net.block_pdn_cbs", false);
                next.imsBlockUce = boolProp(p, "ims.block_uce", false);
                next.imsBlockUt = boolProp(p, "ims.block_ut", false);
                next.imsBlockUssd = boolProp(p, "ims.block_ussd", false);
                next.simBlockStkBip = boolProp(p, "sim.block_stk_bip", false);
                next.simBlockStkLoc = boolProp(p, "sim.block_stk_loc", false);
                next.simBlockStkSms = boolProp(p, "sim.block_stk_sms", false);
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

    private static boolean oomNackProp(Properties p) {
        String v = p.getProperty("sms.nack_mode");
        if (v == null) {
            return false;
        }
        v = v.trim().toLowerCase(Locale.US);
        return "oom".equals(v) || "0xd3".equals(v) || "211".equals(v) || "3".equals(v);
    }

    private static int intProp(Properties p, String key, int def, int min, int max) {
        String v = p.getProperty(key);
        if (v == null) {
            return def;
        }
        try {
            int n = Integer.parseInt(v.trim());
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

    private static int pdnBlockMask(Cfg c) {
        int m = 0;
        if (c.netBlockPdnSupl) {
            m |= APN_TYPE_SUPL;
        }
        if (c.netBlockPdnXcap) {
            m |= APN_TYPE_XCAP;
        }
        if (c.netBlockPdnFota) {
            m |= APN_TYPE_FOTA;
        }
        if (c.netBlockPdnCbs) {
            m |= APN_TYPE_CBS;
        }
        return m;
    }

    private static String pdnTypeNames(int mask) {
        StringBuilder sb = new StringBuilder();
        if ((mask & APN_TYPE_SUPL) != 0) {
            sb.append("SUPL");
        }
        if ((mask & APN_TYPE_XCAP) != 0) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append("XCAP");
        }
        if ((mask & APN_TYPE_FOTA) != 0) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append("FOTA");
        }
        if ((mask & APN_TYPE_CBS) != 0) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append("CBS");
        }
        return sb.length() > 0 ? sb.toString() : "UNKNOWN";
    }

    private static Object findArgByClassSuffix(Object[] args, String suffix) {
        if (args == null) {
            return null;
        }
        for (Object a : args) {
            if (a != null && a.getClass().getName().endsWith(suffix)) {
                return a;
            }
        }
        return null;
    }

    private static Message findMessageArg(Object[] args) {
        if (args == null) {
            return null;
        }
        for (int i = args.length - 1; i >= 0; i--) {
            if (args[i] instanceof Message) {
                return (Message) args[i];
            }
        }
        return null;
    }

    private static Bundle findBundleArg(Object[] args) {
        if (args == null) {
            return null;
        }
        for (int i = args.length - 1; i >= 0; i--) {
            if (args[i] instanceof Bundle) {
                return (Bundle) args[i];
            }
        }
        return null;
    }

    private static int dataProfileTypes(Object dp) {
        if (dp == null) {
            return 0;
        }
        try {
            Object apn = XposedHelpers.callMethod(dp, "getApnSetting");
            if (apn != null) {
                return ((Number) XposedHelpers.callMethod(apn, "getApnTypeBitmask")).intValue();
            }
        } catch (Throwable ignored) {
        }
        try {
            return ((Number) XposedHelpers.callMethod(dp, "getSupportedApnTypesBitmask")).intValue();
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static String dataProfileApn(Object dp) {
        if (dp == null) {
            return "unknown";
        }
        try {
            Object apn = XposedHelpers.callMethod(dp, "getApnSetting");
            if (apn != null) {
                Object name = XposedHelpers.callMethod(apn, "getApnName");
                if (name instanceof String && !((String) name).isEmpty()) {
                    return (String) name;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Object name = XposedHelpers.callMethod(dp, "getApn");
            if (name instanceof String && !((String) name).isEmpty()) {
                return (String) name;
            }
        } catch (Throwable ignored) {
        }
        return "unknown";
    }

    private static void failDataSetup(Object dsm, Message cb) {
        if (cb == null) {
            return;
        }
        try {
            XposedHelpers.callMethod(
                dsm,
                "sendCompleteMessage",
                new Class<?>[] { Message.class, int.class },
                cb,
                DATA_ERR_UNSUPPORTED
            );
            return;
        } catch (Throwable ignored) {
        }
        try {
            cb.arg1 = DATA_ERR_UNSUPPORTED;
            cb.sendToTarget();
        } catch (Throwable ignored) {
        }
    }

    private static void failUtMsg(Object utObj, Message msg, ClassLoader cl) {
        if (msg == null) {
            return;
        }
        try {
            Class<?> reasonCls = XposedHelpers.findClassIfExists("android.telephony.ims.ImsReasonInfo", cl);
            if (reasonCls != null) {
                Object reason = XposedHelpers.newInstance(reasonCls, IMS_CODE_UT_NOT_SUPPORTED, 0, "blocked");
                XposedHelpers.callMethod(utObj, "sendFailureReport", msg, reason);
                return;
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> arCls = XposedHelpers.findClass("android.os.AsyncResult", cl);
            XposedHelpers.callStaticMethod(arCls, "forMessage", msg, null, new UnsupportedOperationException("blocked"));
            msg.sendToTarget();
        } catch (Throwable ignored) {
        }
    }

    private static void completeAsyncOk(Message msg, ClassLoader cl) {
        if (msg == null) {
            return;
        }
        try {
            Class<?> arCls = XposedHelpers.findClass("android.os.AsyncResult", cl);
            XposedHelpers.callStaticMethod(
                arCls,
                "forMessage",
                new Class<?>[] { Message.class, Object.class, Throwable.class },
                msg,
                null,
                null
            );
            msg.sendToTarget();
        } catch (Throwable ignored) {
        }
    }

    private static boolean isUssdExtras(Bundle b, ClassLoader cl) {
        if (b == null) {
            return false;
        }
        if (b.getBoolean("android:ussd", false)) {
            return true;
        }
        try {
            Class<?> mmtel = XposedHelpers.findClassIfExists("android.telephony.ims.feature.MmTelFeature", cl);
            if (mmtel != null) {
                Object key = XposedHelpers.getStaticObjectField(mmtel, "EXTRA_IS_USSD");
                if (key instanceof String && b.getBoolean((String) key, false)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isUnknownCallExtras(Bundle b, ClassLoader cl) {
        if (b == null) {
            return false;
        }
        if (b.getBoolean("android:isUnknown", false)) {
            return true;
        }
        try {
            Class<?> mmtel = XposedHelpers.findClassIfExists("android.telephony.ims.feature.MmTelFeature", cl);
            if (mmtel != null) {
                Object key = XposedHelpers.getStaticObjectField(mmtel, "EXTRA_IS_UNKNOWN_CALL");
                if (key instanceof String && b.getBoolean((String) key, false)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static String sessionAddress(Object session) {
        if (session == null) {
            return null;
        }
        try {
            Object profile = XposedHelpers.callMethod(session, "getCallProfile");
            if (profile != null) {
                Object oi = XposedHelpers.callMethod(profile, "getCallExtra", "oi");
                if (oi instanceof String && !((String) oi).isEmpty()) {
                    return (String) oi;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void rejectImsSession(Object session, int reason) {
        if (session == null) {
            return;
        }
        try {
            XposedHelpers.callMethod(session, "reject", new Class<?>[] { int.class }, reason);
            return;
        } catch (Throwable ignored) {
        }
        try {
            XposedHelpers.callMethod(session, "terminate", new Class<?>[] { int.class }, reason);
        } catch (Throwable ignored) {
        }
    }

    private static boolean shouldBlockStk(String cmdName, Cfg c) {
        if (cmdName == null) {
            return false;
        }
        if (c.simBlockStkLoc && "PROVIDE_LOCAL_INFORMATION".equals(cmdName)) {
            return true;
        }
        if (c.simBlockStkSms && "SEND_SMS".equals(cmdName)) {
            return true;
        }
        if (c.simBlockStkBip) {
            return "OPEN_CHANNEL".equals(cmdName)
                || "SEND_DATA".equals(cmdName)
                || "RECEIVE_DATA".equals(cmdName)
                || "CLOSE_CHANNEL".equals(cmdName)
                || "GET_CHANNEL_STATUS".equals(cmdName);
        }
        return false;
    }

    private static void rejectStkCommand(Object catService, Object cmdDet, ClassLoader cl) {
        if (catService == null || cmdDet == null) {
            return;
        }
        try {
            Class<?> rcCls = XposedHelpers.findClassIfExists("com.android.internal.telephony.cat.ResultCode", cl);
            if (rcCls == null) {
                return;
            }
            Object code = null;
            try {
                code = XposedHelpers.getStaticObjectField(rcCls, "BEYOND_TERMINAL_CAPABILITY");
            } catch (Throwable ignored) {
            }
            if (code == null) {
                code = XposedHelpers.getStaticObjectField(rcCls, "CMD_TYPE_NOT_UNDERSTOOD");
            }
            if (code == null) {
                return;
            }
            Class<?> detCls = XposedHelpers.findClassIfExists("com.android.internal.telephony.cat.CommandDetails", cl);
            Class<?> respCls = XposedHelpers.findClassIfExists("com.android.internal.telephony.cat.ResponseData", cl);
            if (detCls != null && respCls != null) {
                XposedHelpers.callMethod(
                    catService,
                    "sendTerminalResponse",
                    new Class<?>[] { detCls, rcCls, boolean.class, int.class, respCls },
                    cmdDet,
                    code,
                    false,
                    0,
                    null
                );
                return;
            }
            XposedHelpers.callMethod(catService, "sendTerminalResponse", cmdDet, code, false, 0, null);
        } catch (Throwable ignored) {
        }
    }

    private static void cancelIncomingUssd(Object phone) {
        if (phone == null) {
            return;
        }
        try {
            Object ci = getRil(phone);
            if (ci != null) {
                XposedHelpers.callMethod(ci, "cancelPendingUssd", (Message) null);
                return;
            }
        } catch (Throwable ignored) {
        }
        try {
            Object ct = fieldObj(phone, "mCT");
            if (ct != null) {
                XposedHelpers.callMethod(ct, "cancelUSSD");
            }
        } catch (Throwable ignored) {
        }
    }

    private static byte[] cbPduFromMsg(Object arg) {
        if (!(arg instanceof Message)) {
            return null;
        }
        Object obj = ((Message) arg).obj;
        if (obj instanceof byte[]) {
            return (byte[]) obj;
        }
        if (obj != null) {
            Object res = fieldObj(obj, "result");
            if (res instanceof byte[]) {
                return (byte[]) res;
            }
        }
        return null;
    }

    private static int cbSerial(byte[] pdu) {
        if (pdu == null || pdu.length < 2) {
            return -1;
        }
        return ((pdu[0] & 0xff) << 8) | (pdu[1] & 0xff);
    }

    private static int cbMsgId(byte[] pdu) {
        if (pdu == null || pdu.length < 4) {
            return -1;
        }
        return ((pdu[2] & 0xff) << 8) | (pdu[3] & 0xff);
    }

    private static int cbDcs(byte[] pdu) {
        if (pdu == null || pdu.length < 5) {
            return -1;
        }
        return pdu[4] & 0xff;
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

    private static void sendGsmNack(Object handler, int result) {
        try {
            XposedHelpers.callMethod(
                handler,
                "acknowledgeLastIncomingSms",
                new Class<?>[] { boolean.class, int.class, Message.class },
                false,
                result,
                null
            );
        } catch (Throwable ignored) {
        }
    }

    private static void sendImsNack(Object cb, int result) {
        if (cb == null) {
            return;
        }
        try {
            XposedHelpers.callMethod(cb, "onSmsInjectedResult", result);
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

    private static Object fieldObj(Object obj, String name) {
        if (obj == null) {
            return null;
        }
        try {
            return XposedHelpers.getObjectField(obj, name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int intField(Object obj, String name, int def) {
        if (obj == null) {
            return def;
        }
        try {
            return XposedHelpers.getIntField(obj, name);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static Context ctxFromField(Object obj, String name) {
        Object v = fieldObj(obj, name);
        if (v instanceof Context) {
            Context c = (Context) v;
            cachePhoneCtx(c);
            return c;
        }
        return null;
    }

    private static Context ctxFromPhone(Object phone) {
        if (phone == null) {
            return null;
        }
        try {
            Object v = XposedHelpers.callMethod(phone, "getContext");
            if (v instanceof Context) {
                Context c = (Context) v;
                cachePhoneCtx(c);
                return c;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void cachePhoneCtx(Context ctx) {
        if (ctx != null && phoneCtx == null) {
            Context app = ctx.getApplicationContext();
            phoneCtx = app != null ? app : ctx;
        }
    }

    private static String formatTime(long ms) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(ms));
    }

    private static String hexHead(byte[] data, int max) {
        if (data == null || data.length == 0) {
            return "<none>";
        }
        int n = Math.min(data.length, max);
        char[] hex = "0123456789ABCDEF".toCharArray();
        StringBuilder sb = new StringBuilder(n * 2 + 3);
        for (int i = 0; i < n; i++) {
            int v = data[i] & 0xff;
            sb.append(hex[v >>> 4]).append(hex[v & 0x0f]);
        }
        if (data.length > n) {
            sb.append("...");
        }
        return sb.toString();
    }

    private static String techName(int tech) {
        switch (tech) {
            case 1:
                return "GPRS";
            case 2:
                return "EDGE";
            case 16:
                return "GSM";
            default:
                return "TECH_" + tech;
        }
    }

    private static String niTypeName(int type) {
        switch (type) {
            case 1:
                return "VOICE";
            case 2:
                return "UMTS_SUPL";
            case 3:
                return "UMTS_CTRL_PLANE";
            case 4:
                return "EMERGENCY_SUPL";
            default:
                return "UNKNOWN";
        }
    }

    private static boolean is2g(int tech) {
        return tech == 1 || tech == 2 || tech == 16;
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

    private static int gsm2gMask(ClassLoader cl) {
        try {
            Class<?> raf = XposedHelpers.findClass("android.telephony.RadioAccessFamily", cl);
            int m = XposedHelpers.getStaticIntField(raf, "RAF_GSM")
                | XposedHelpers.getStaticIntField(raf, "RAF_GPRS")
                | XposedHelpers.getStaticIntField(raf, "RAF_EDGE");
            if (m != 0) {
                return m;
            }
        } catch (Throwable ignored) {
        }
        return Build.VERSION.SDK_INT >= 30 ? 0x8003 : 0x10006;
    }

    private static int strip2g(int raf, ClassLoader cl) {
        int mask = gsm2gMask(cl);
        if ((raf & mask) == 0) {
            return raf;
        }
        int next = raf & ~mask;
        return next != 0 ? next : rafFromMode(cl, MODE_LTE_ONLY);
    }

    private static long strip2gLong(long raf, ClassLoader cl) {
        long mask = gsm2gMask(cl) & 0xffffffffL;
        if ((raf & mask) == 0L) {
            return raf;
        }
        long next = raf & ~mask;
        return next != 0L ? next : (rafFromMode(cl, MODE_LTE_ONLY) & 0xffffffffL);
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