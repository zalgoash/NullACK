package app.nullack;

import android.os.Message;
import android.telephony.SmsMessage;

import java.util.LinkedHashMap;
import java.util.Map;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class Hook implements IXposedHookLoadPackage {

    private static final boolean DROP_SMS = false;
    private static final int RESULT_HANDLED = 1;
    private static final int RESULT_GENERIC_ERROR = 2;
    private static final int GSM_CAUSE_UNSPECIFIED = 0xff;

    private final ThreadLocal<Boolean> nackGsm = ThreadLocal.withInitial(() -> false);
    private final ThreadLocal<Boolean> nackIms = ThreadLocal.withInitial(() -> false);

    private final Map<String, Boolean> seen = new LinkedHashMap<String, Boolean>(128, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > 256;
        }
    };

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"com.android.phone".equals(lpparam.packageName)) {
            return;
        }

        ClassLoader cl = lpparam.classLoader;
        Class<?> inbound = XposedHelpers.findClassIfExists("com.android.internal.telephony.InboundSmsHandler", cl);
        if (inbound == null) {
            return;
        }

        XposedBridge.hookAllMethods(inbound, "handleNewSms", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                nackGsm.set(false);
                SmsMessage sms = getSms(param.args);
                if (sms == null || sms.isStatusReportMessage()) {
                    return;
                }

                String key = smsKey(sms);
                boolean dup;
                synchronized (seen) {
                    dup = seen.containsKey(key);
                    if (!dup && !DROP_SMS) {
                        seen.put(key, Boolean.TRUE);
                    }
                }

                logSpecialSms("GSM", sms, dup);

                if (DROP_SMS || dup) {
                    sendGsmNack(param.thisObject);
                    param.setResult(null);
                    return;
                }

                nackGsm.set(true);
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
                SmsMessage sms = getSms(param.args);
                if (sms == null || sms.isStatusReportMessage()) {
                    return;
                }

                String key = smsKey(sms);
                boolean dup;
                synchronized (seen) {
                    dup = seen.containsKey(key);
                    if (!dup && !DROP_SMS) {
                        seen.put(key, Boolean.TRUE);
                    }
                }

                logSpecialSms("IMS", sms, dup);

                if (DROP_SMS || dup) {
                    sendImsNack(XposedHelpers.getObjectField(param.args[0], "userObj"));
                    param.setResult(null);
                    return;
                }

                nackIms.set(true);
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

    private static void logSpecialSms(String path, SmsMessage sms, boolean dup) {
        try {
            int pid = sms.getProtocolIdentifier();
            SmsMessage.MessageClass cls = sms.getMessageClass();
            String type = null;

            if (pid == 0x40) {
                type = "TYPE_0";
            } else if (cls == SmsMessage.MessageClass.CLASS_2 && (pid == 0x7f || pid == 0x7c)) {
                type = "USIM_OTA";
            } else if (cls == SmsMessage.MessageClass.CLASS_0) {
                type = "CLASS_0";
            }

            if (type == null) {
                return;
            }

            byte[] pdu = sms.getPdu();
            XposedBridge.log(
                "[SmsAlert] type=" + type
                    + " path=" + path
                    + " dup=" + dup
                    + " from=" + sms.getOriginatingAddress()
                    + " smsc=" + sms.getServiceCenterAddress()
                    + " pid=0x" + Integer.toHexString(pid)
                    + " cls=" + cls
                    + " pduLen=" + (pdu != null ? pdu.length : 0)
            );
        } catch (Throwable ignored) {
        }
    }

    private static String smsKey(SmsMessage sms) {
        String addr = sms.getOriginatingAddress();
        String body = sms.getMessageBody();
        return (addr != null ? addr : "") + '\0' + sms.getTimestampMillis() + '\0' + (body != null ? body : "");
    }
}