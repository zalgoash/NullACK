# NullACK

Xposed/LSPosed module for `com.android.phone` and `android`. Hooks SMS, CSFB/VoLTE calls, 2G fallback, SUPL/MT-LR, EAP-SIM/AKA, secondary PDNs, IMS UCE/UT/USSD, and Cell Broadcast.

[![License: MPL 2.0](https://img.shields.io/badge/License-MPL_2.0-0060DF?style=flat&logo=mozilla&logoColor=white&labelColor=202124)](https://opensource.org/licenses/MPL-2.0)

## Scope

Enable the module in LSPosed for:
- `com.android.phone`
- `android` (needed for GNSS and MT-LR hooks)

## Files

| Role | Primary path | Fallback path |
| --- | --- | --- |
| Config | `/data/data/com.android.phone/radio.prop` | `/data/user_de/0/com.android.phone/radio.prop` |
| Log | `/data/data/com.android.phone/radio.log` | `/data/user_de/0/com.android.phone/radio.log` |

- First load generates `radio.prop` with defaults.
- File edits apply automatically whenever mtime or size changes, so `com.android.phone` hooks do not need a reboot.
- Booleans accept `true`, `1`, `on`, `yes` and `false`, `0`, `off`, `no` (case-insensitive).
- Alerts use the `nullstate_alerts` notification channel.
- `[SmsAlert]`, `[CbAlert]`, and `[GnssAlert]` entries always go to the Xposed log even when `debug.log` is off.

## Config Keys

| Key | Default | Bounds / Effect |
| --- | --- | --- |
| `sms.nack` | `true` | Return an error ACK on incoming SMS (`GSM cause 0xff` / `RESULT_GENERIC_ERROR`) and dedupe up to 256 messages by sender, timestamp, and body |
| `sms.drop_all` | `false` | Drop and NACK incoming non-status-report SMS |
| `sms.block_special` | `true` | Block `TYPE_0` (PID `0x40`), `USIM_OTA` (PID `0x7c-0x7f`), and `CLASS_0` |
| `sms.block_wap_push` | `true` | Block ports `2948`/`2949` along with `WapPushOverSms.dispatchWapPdu` |
| `sms.block_data` | `false` | Drop SMS carrying any other destination port `>= 0` |
| `sms.block_cb` | `false` | Ignore Cell Broadcast messages and force `setGsmBroadcastActivation(false)` |
| `sms.notify_class0` | `true` | Show a notification when `CLASS_0` gets blocked |
| `alert.notify` | `true` | Notify on non-call blocks |
| `call.nullstate` | `false` | Bounce radio to LTE-only for a short window if LTE-to-CS fallback happens while idle |
| `call.volte_nullstate` | `false` | Drop incoming VoLTE/IMS ringing notifications |
| `call.notify` | `true` | Notify when a call is blocked |
| `call.return_delay_ms` | `4000` | `500-30000`, wait time before restoring the original network mode |
| `call.cooldown_ms` | `8000` | `1000-60000`, minimum gap between bounces per SIM |
| `net.block_2g` | `false` | Strip GSM/GPRS/EDGE RAF bits and re-apply on 2G poll results (10s per-SIM throttle) |
| `net.block_supl` | `false` | Clear SUPL CarrierConfig keys, stub `GnssConfiguration` and `GnssNetworkConnectivityHandler`, drop MT-LR NI notifications |
| `net.block_eap_sim` | `false` | Clear carrier Wi-Fi CarrierConfig keys and reject `getIccAuthentication` for non-ISIM EAP-SIM (`128`) and EAP-AKA (`129`) |
| `net.block_pdn_supl` | `false` | Reject `setupDataCall` for `SUPL` (`0x4`) |
| `net.block_pdn_xcap` | `false` | Reject `setupDataCall` for `XCAP` (`0x800`) |
| `net.block_pdn_fota` | `false` | Reject `setupDataCall` for `FOTA` (`0x20`) |
| `net.block_pdn_cbs` | `false` | Reject `setupDataCall` for `CBS` (`0x80`) |
| `ims.block_uce` | `false` | Turn off RCS presence/options CarrierConfig flags and drop `UceController`/`PublishControllerImpl` calls |
| `ims.block_ut` | `false` | Fail `ImsUt` query, update, and transact calls |
| `ims.block_ussd` | `false` | Reject incoming SIP USSD sessions and drop `onIncomingUSSD` on IMS/GSM |
| `debug.log` | `false` | Write hook events to `radio.log` |

Notes:
- Any `DataProfile` with `DEFAULT` (`17`) or `IMS` (`64`) bypasses `net.block_pdn_*` checks.
- `call.nullstate` will not bounce if a call is dialing, alerting, active, or on hold. Restoring the network mode still strips 2G bits when `net.block_2g=true`.
- GNSS hooks inside `android` read `suplBlockedFlag` and `alertNotifyFlag` synced from `com.android.phone` via `CarrierConfigManager` bundles.

## Examples

Check active config:

```sh
adb shell su -c "cat /data/data/com.android.phone/radio.prop"
```

Strict profile (no 2G, no SUPL, no EAP-SIM, no secondary PDNs, no UCE/UT/USSD):

```sh
adb shell su -c "cat <<'EOF' > /data/data/com.android.phone/radio.prop
sms.nack=true
sms.block_special=true
sms.block_wap_push=true
sms.block_data=true
sms.block_cb=true
net.block_2g=true
net.block_supl=true
net.block_eap_sim=true
net.block_pdn_supl=true
net.block_pdn_xcap=true
net.block_pdn_fota=true
net.block_pdn_cbs=true
ims.block_uce=true
ims.block_ut=true
ims.block_ussd=true
alert.notify=true
debug.log=true
EOF"
```

Block incoming calls via CSFB bounce + VoLTE drop:

```sh
adb shell su -c "cat <<'EOF' > /data/data/com.android.phone/radio.prop
call.nullstate=true
call.volte_nullstate=true
call.notify=true
call.return_delay_ms=3000
call.cooldown_ms=8000
debug.log=true
EOF"
```

Toggle one key in place:

```sh
adb shell su -c "sed -i 's/^net.block_2g=.*/net.block_2g=true/' /data/data/com.android.phone/radio.prop"
```

Keep the file readable when recreated as root:

```sh
adb shell su -c "chmod 644 /data/data/com.android.phone/radio.prop"
```

Tail module log:

```sh
adb shell su -c "tail -f /data/data/com.android.phone/radio.log"
```

Sample `radio.log` output:

```text
14:02:11.304 init sdk=34 model=Pixel
14:02:18.912 [SmsAlert] type=TYPE_0 path=GSM blocked=true dup=false from=+15550100 smsc=+15550199 pid=0x40 cls=UNKNOWN port=-1 pduLen=24
14:03:05.118 csfb sim=0 orig=32771 lte=4096
14:03:09.122 restore sim=0 raf=32771
14:04:41.007 pdn blocked sim=0 type=SUPL apn=supl mask=0x4
14:05:10.553 eap_sim blocked app=2 auth=128 uid=1000
```

Reset to defaults:

```sh
adb shell su -c "rm -f /data/data/com.android.phone/radio.prop /data/user_de/0/com.android.phone/radio.prop && pkill com.android.phone"
```

## Troubleshooting

- Missing `radio.prop` usually means `com.android.phone` is not enabled in LSPosed, or the device has not rebooted since enabling it.
- Edits get ignored when the file is 0 bytes or unreadable (permissions should be `644`).
- Switching `net.block_supl` from `true` back to `false` requires a carrier config reload or reboot so `system_server` drops the cached `suplBlockedFlag`.
- When `radio.log` stays empty, confirm `debug.log=true` and inspect LSPosed logs for `[SmsAlert]`, `[CbAlert]`, or `[GnssAlert]`.