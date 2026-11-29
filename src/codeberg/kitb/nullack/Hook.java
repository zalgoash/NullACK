package org.codeberg.kitb.nullack;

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
    private static final boolean BLOCK_SPECIAL_SMS = true;
    private static final boolean BLOCK_WAP_PUSH = true;
    private static final boolean BLOCK_DATA_SMS = true;

    private static final int RESULT_HANDLED = 1;
    private static final int RESULT_GENERIC_ERROR = 2;
    private static final int GSM_CAUSE_UNSPECIFIED = 0xff;
    private static final int PORT_WAP_PUSH = 2948;
    private static final int PORT_WAP_PUSH_SECURE = 2949;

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

                String special = specialType(sms);
                boolean block = DROP_SMS || shouldBlock(special);

                String key = smsKey(sms);
                boolean dup;
                synchronized (seen) {
                    dup = seen.containsKey(key);
                    if (!dup && !DROP_SMS) {
                        seen.put(key, Boolean.TRUE);
                    }
                }

                if (special != null) {
                    logSpecialSms(special, "GSM", sms, block, dup);
                }

                if (block || dup) {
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

                String special = specialType(sms);
                boolean block = DROP_SMS || shouldBlock(special);

                String key = smsKey(sms);
                boolean dup;
                synchronized (seen) {
                    dup = seen.containsKey(key);
                    if (!dup && !DROP_SMS) {
                        seen.put(key, Boolean.TRUE);
                    }
                }

                if (special != null) {
                    logSpecialSms(special, "IMS", sms, block, dup);
                }

                if (block || dup) {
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

        Class<?> wapPush = XposedHelpers.findClassIfExists("com.android.internal.telephony.WapPushOverSms", cl);
        if (wapPush != null) {
            XposedBridge.hookAllMethods(wapPush, "dispatchWapPdu", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!BLOCK_WAP_PUSH) {
                        return;
                    }
                    int len = param.args.length > 0 && param.args[0] instanceof byte[]
                        ? ((byte[]) param.args[0]).length
                        : 0;
                    XposedBridge.log("[SmsAlert] type=WAP_PUSH_DISPATCH blocked=true pduLen=" + len);
                    param.setResult(RESULT_GENERIC_ERROR);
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

    private static boolean shouldBlock(String type) {
        if (type == null) {
            return false;
        }
        if ("WAP_PUSH".equals(type)) {
            return BLOCK_WAP_PUSH;
        }
        if (type.startsWith("DATA_PORT_")) {
            return BLOCK_DATA_SMS;
        }
        return BLOCK_SPECIAL_SMS;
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

    private static void logSpecialSms(String type, String path, SmsMessage sms, boolean blocked, boolean dup) {
        try {
            byte[] pdu = sms.getPdu();
            int port = getDestPort(sms);
            XposedBridge.log(
                "[SmsAlert] type=" + type
                    + " path=" + path
                    + " blocked=" + blocked
                    + " dup=" + dup
                    + " from=" + sms.getOriginatingAddress()
                    + " smsc=" + sms.getServiceCenterAddress()
                    + " pid=0x" + Integer.toHexString(sms.getProtocolIdentifier())
                    + " cls=" + sms.getMessageClass()
                    + " port=" + port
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