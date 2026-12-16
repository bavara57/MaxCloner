# รายงานสิ่งที่แก้ไข (branch `dev/space-manager`)

ฐานโค้ด: fork MaxCloner (commit `fd3f410`) ซึ่งเป็น fork ของ NewBlackbox  
งานทั้งหมดทำบนสำเนาในเครื่อง ไม่ได้แก้ upstream และไม่ได้ push ไปที่ใด

## 1. ผลตรวจสอบข้อจำกัดจำนวนแอปโคลน

| ชั้น | ผลตรวจ | ตำแหน่งในโค้ด |
|---|---|---|
| UI | **ไม่มีเพดานจำนวน Space** แต่มี *ข้อสมมติว่า id ต่อเนื่องกัน* (ใช้ `fragmentList.size` เป็น id) ซึ่งจะผิดเมื่อลบ Space ที่อยู่กลางลำดับ | `view/main/MainActivity.kt` `initViewPager()`, `scanUser()` |
| โค้ดเอนจิน (จำนวน Space) | **ไม่มีเพดาน** `createUser()` สร้าง record ตามที่ขอ | `Bcore/.../core/system/user/BUserManagerService.java` `createUser()` |
| โค้ดเอนจิน (โปรเซสพร้อมกัน) | **เพดานจริงคือ 50 slot** ทุกโปรเซสของทุกแอปในทุก Space ใช้ slot ร่วมกัน เต็มแล้วเดิมโยน `RuntimeException("No processes available")` | `Bcore/.../proxy/ProxyManifest.java` `FREE_COUNT = 50`; `BProcessManagerService.getUsingBPidL()` |
| Android OS | โปรเซสแคชถูกระบบฆ่าได้เสมอ; `PER_USER_RANGE = 100000` ไม่ใช่ข้อจำกัดในทางปฏิบัติ | `BUserHandle.java` |
| ทรัพยากรเครื่อง | RAM ต่อโปรเซส และพื้นที่เก็บข้อมูลต่อ Space (base APK ใช้ร่วมกันต่อแพ็กเกจ ไม่ถูกคัดลอกต่อ Space) | `BEnvironment.java`, `CopyExecutor.java` |

ตามเงื่อนไขของคุณ **คง slot ไว้ 50** และไม่ได้ตั้งเพดานจำนวน Space

## 2. สิ่งที่ถอดออก (ลบโค้ด ไม่ใช่แค่ปิดสวิตช์)

| รายการ | ไฟล์ที่ถูกลบ/แก้ |
|---|---|
| ปลอมตำแหน่ง + จอยสติ๊ก | `BLocationManager`, `BLocationManagerService`, `ILocationManagerProxy`, `entity/location/*`, AIDL ที่เกี่ยวข้อง, `view/fake/*`, `app/rocker/*`, `RockerView`, `EnFloatView`, เมนู/เลย์เอาต์/ไลบรารี osmdroid; ตัด hook `getCellLocation/getAllCellInfo/getNeighboringCellInfo` ใน `ITelephonyManagerProxy` |
| AntiDetection (ซ่อน path จากแอป) | `Bcore/src/main/cpp/Utils/AntiDetection.cpp` + รายการใน `Android.mk` |
| ปลอมค่า system property (Pixel 6, fingerprint ฯลฯ) | `Bcore/src/main/cpp/Utils/VirtualSpoof.cpp` + รายการใน `Android.mk` |
| `AntiVirtualDetectProxy` และการข้าม ContentProvider ที่ตรวจจับ sandbox (รวมชื่อเฉพาะของ TikTok/Meituan) | `fake/service/AntiVirtualDetectProxy.java`, `BActivityThread.isAntiDetectProvider` และจุดเรียก 2 แห่ง |
| ซ่อนคลาส Xposed | `hideXposed` ใน `VMClassLoaderHook`, `BoxCore.cpp`, `NativeCore.java` |
| สวิตช์ "Hide Root" | `IOCore.hideRoot`, `ClientConfiguration.isHideRoot`, `AppSystemEnv.isBlackPackage`, หน้าตั้งค่า, `BlackBoxLoader` |
| **ตัวอัปโหลด log ไปเซิร์ฟเวอร์ภายนอก** (พบระหว่างตรวจ) | `utils/LogSender.java`, `BlackBoxCore.sendLogs`, จุดเรียกใน `SimpleCrashFix`, ปุ่มใน `SettingFragment` — โค้ดนี้ส่ง logcat ทั้งหมดไปยัง `logs-sender-api.vercel.app` เมื่อมีค่า chat id; ในเวอร์ชันนี้ค่าเป็น `null` จึงไม่ทำงาน แต่ลบทิ้งเพื่อไม่ให้เปิดใช้โดยบังเอิญได้ |

หมายเหตุ: ลิงก์กลุ่ม Telegram ของ upstream ถูกนำออกจากเมนู ลิงก์ซอร์สชี้ไปที่ repo MaxCloner

## 3. สิ่งที่เพิ่ม

### 3.1 จัดการโปรเซสที่ไม่ได้ใช้งาน (ข้อ 3-4)
- `Bcore/.../core/system/IdleProcessPolicy.java` ตรรกะล้วน ๆ (ไม่พึ่ง Android) ตัดสินว่าโปรเซสใด "หยุดได้อย่างปลอดภัย"  
  **เงื่อนไข:** ระบบ Android จัดเป็น *cached* (importance ≥ 400) **และ** ไม่ถูกใช้งานมาแล้วอย่างน้อย 30 วินาที  
  โปรเซสที่อยู่เบื้องหน้า มองเห็นอยู่ มี foreground service หรือ service ที่กำลังทำงาน (importance < 400) **ไม่มีทางถูกเลือก**  
  โปรเซสที่ไม่ทราบสถานะ (ไม่อยู่ในรายการของระบบ) ก็ไม่ถูกแตะ
- `BProcessManagerService`:
  - เมื่อ slot เต็ม → หยุดโปรเซสที่ใช้งานนานที่สุดตามเงื่อนไขข้างต้น แล้วใช้ slot นั้น; ถ้าไม่มีอะไรหยุดได้ปลอดภัย จะ **ไม่เริ่มโปรเซสใหม่** (คืน `null` พร้อมบันทึก log) แทนการแครชด้วย `RuntimeException` เดิม
  - `trimIdleProcesses(minIdleMs)` และ `getProcessStatsJson()` (ผ่าน AIDL `IBActivityManagerService`) สำหรับ UI
  - `onProcessDie()` ทำงานซ้ำได้ปลอดภัย (flag `dead`) และลบเฉพาะ record ของตัวเอง ป้องกันการลบ record/โฟลเดอร์ของโปรเซสใหม่ที่ใช้ slot เดิม (แก้ race ที่มีอยู่เดิม)
  - `ProcessRecord.lastActiveMs` อัปเดตทุกครั้งที่มีการเรียกใช้โปรเซสนั้น
- **การรักษาข้อมูล/Session:** ข้อมูลทั้งหมดอยู่บนดิสก์ (`data/user/<id>/<package>`) การหยุดโปรเซสแคชเป็นสิ่งเดียวกับที่ Android ทำเองอยู่แล้ว เมื่อเปิดแอปใหม่ ข้อมูลและ cookie ที่แอปบันทึกลงดิสก์แล้วจะอยู่ครบ ข้อมูลที่แอปยังไม่เขียนลงดิสก์ก่อนถูกฆ่า (เช่น cookie ของ WebView ที่ยังไม่ flush) ซ้ำรอยความเสี่ยงเดียวกับการที่ระบบฆ่าแอปเอง ไม่ใช่สิ่งที่โค้ดนี้ควบคุมได้

### 3.2 ตัวจัดการ Space (ข้อ 8-9) — เมนู ⋮ → "จัดการ Space"
- แดชบอร์ด: จำนวน Space, จำนวนแอปโคลน, โปรเซสที่ทำงาน (x/50), RAM (PSS รวมของโปรเซสโคลน), พื้นที่ข้อมูลโคลน, พื้นที่ว่างของเครื่อง
- ค้นหาตามชื่อ Space / ชื่อกลุ่ม / ชื่อแอป / package
- จัดกลุ่ม Space (ตั้งชื่อกลุ่มได้) แสดงเป็นหัวข้อ
- เปลี่ยนชื่อ, หยุดทุกแอปใน Space, ลบ Space (ยืนยันก่อน; ลบแอปและข้อมูลทั้งหมดของ Space นั้น)
- ปุ่ม "หยุดโปรเซสที่ไม่ได้ใช้งาน"
- เปิด Space ที่เลือกได้ทันที
- ลบแอปโคลนทีละตัว/ล้างข้อมูลแอป: ใช้เมนูกดค้างบนไอคอนแอปเหมือนเดิม
- แก้ pager ให้ผูกกับ id จริงของ Space (`SpaceFilter.nextSpaceId`, `ViewPagerAdapter.getItemId`) จึงไม่พังเมื่อลบ Space กลางลำดับ; แก้ปุ่ม + และผลลัพธ์การเลือกไฟล์ที่เดิมใช้ "ตำแหน่งหน้า" แทน id
- ข้อมูลชื่อ/กลุ่มเก็บใน SharedPreferences เดิม (`Remark<id>`, `Group<id>`)

### 3.3 ส่งออกบันทึกปัญหา (ข้อ 10) — เมนู ⋮ → "ส่งออกบันทึกปัญหา"
- สร้างไฟล์ข้อความ: เวอร์ชันแอป, Android/รุ่นเครื่อง, การใช้ทรัพยากร, รายการ Space (เฉพาะ id, จำนวนแอป, package), logcat ล่าสุด
- ไม่รวมชื่อ Space/ชื่อกลุ่ม (ผู้ใช้อาจตั้งเป็นข้อมูลส่วนตัว)
- ผ่าน `LogRedactor` ปิดบัง: header Authorization/Cookie/Set-Cookie, Bearer token, JWT, คู่ key=value / `"key":"value"` ของรหัสผ่าน token session cookie (รวมชื่อทั่วไปของ Facebook/TikTok เช่น `c_user`, `xs`, `fb_dtsg`, `sessionid`, `msToken`), อีเมล, สตริงยาว ≥ 40 ตัวที่ดูเหมือน token
- ผู้ใช้เลือกตำแหน่งบันทึกไฟล์เอง (Storage Access Framework) **ไม่มีการอัปโหลดอัตโนมัติ**
- การกรองใช้วิธี pattern จึงไม่รับประกันว่าจับได้ทุกรูปแบบ ควรเปิดดูไฟล์ก่อนส่งให้ผู้อื่น (ข้อความนี้ระบุอยู่ในหัวไฟล์ด้วย)

### 3.4 ความปลอดภัยอื่น ๆ
- `android:allowBackup="false"` — เดิมเป็น `true` ซึ่งทำให้ข้อมูลของโคลนทั้งหมด (อยู่ใต้โฟลเดอร์ข้อมูลของแอปโฮสต์) ถูกดึงด้วย `adb backup`/ระบบสำรองข้อมูลได้
- ไม่มีโฆษณา ไม่มี SDK การเงิน/วิเคราะห์ ไม่มีระบบสมาชิก/VIP (ตรวจ dependency และค้นสตริงใน APK แล้ว; สิทธิ์ `BILLING` ใน Bcore มีไว้ให้แอปที่ถูกโคลนใช้ ไม่ใช่ของแอปนี้)

## 4. ผลตรวจการแยกข้อมูลระหว่าง Space (ข้อ 5) — จากการอ่านโค้ด

| ด้าน | ผล | หลักฐาน |
|---|---|---|
| ข้อมูลแอป (`/data/data/<pkg>`) | **แยกตาม Space** ด้วยการ redirect path | `IOCore.enableRedirect` ใช้ `packageInfo.dataDir` ของ user นั้น |
| ที่เก็บภายนอก (`/sdcard`, `/storage/emulated/0`) | **แยกตาม Space** | redirect ไป `BEnvironment.getExternalUserDir(userId)` |
| WebView (cookie/session บนเว็บ) | **แยกตาม Space** บน Android 9+ ด้วย `WebView.setDataDirectorySuffix(userId:pkg:process)` | `BActivityThread.java:392` — **Android 5-8 ไม่มีการแยก** WebView ระหว่าง Space (API ไม่รองรับ) |
| บัญชีระบบจำลอง (AccountManager) | แยกตาม user id | `BAccountManagerService` ใช้ `mUserAccountsMap` ตาม userId |
| ที่เก็บ/ตัวแปร process | แยก (slot โปรเซสคนละตัว, `/proc/<bpid>/cmdline` จำลอง) | `BEnvironment.getProcDir` |
| **ข้อยกเว้นโดยการออกแบบ** `/sdcard/Pictures` | **ใช้ร่วมกันกับเครื่องจริงและทุก Space** (เพื่อให้รูปที่บันทึกโผล่ในแกลเลอรี) | `IOCore` `blackRule.add("/sdcard/Pictures")` |
| คลิปบอร์ด | **ใช้ร่วมกัน** (ไม่มี hook แยก) | ไม่พบการ proxy ใน `HookManager` |
| ANDROID_ID | **ใช้ค่าของเครื่องร่วมกัน** (โค้ดแทนที่เฉพาะค่าที่ไม่ถูกต้อง) | `AndroidIdProxy` — ตามเงื่อนไขของคุณ **ไม่ได้ปลอมค่าอุปกรณ์** |
| UID ของลินุกซ์ | **ทุกโปรเซสโคลนใช้ UID ของโฮสต์ร่วมกัน** การแยกจึงไม่ถูกบังคับโดยเคอร์เนล | `ProcessRecord.uid = Process.myUid()` |

ข้อสรุป: การแยกข้อมูลเป็นระดับ "path redirect ในผู้ใช้" ไม่ใช่ sandbox ระดับ OS แอปที่อ่านข้อมูลผ่านช่องทางที่ไม่ผ่าน hook (native code เฉพาะทาง) อาจเห็นข้ามกันได้ ผมยังไม่ได้พิสูจน์ด้วยการทดสอบบนเครื่องจริง (ดู TEST_REPORT_TH.md ข้อ T5)

## 5. สิ่งที่ยังไม่ได้ทำ / ความเสี่ยงที่ยังเหลือ

1. **Component ที่ `exported="true"` 301 รายการใน `Bcore/AndroidManifest.xml`** (proxy activity/service/provider ของแต่ละ slot) เป็นพื้นผิวโจมตีจากแอปอื่นในเครื่อง ผมไม่ได้เปลี่ยน เพราะแก้โดยไม่ทดสอบบนเครื่องจริงอาจทำให้เอนจินเปิดแอปไม่ได้
2. `network_security_config` อนุญาต cleartext (จำเป็นเพื่อไม่ให้แอปโคลนพังเพราะนโยบายของโฮสต์) ไม่ได้เปลี่ยน
3. ค่า IMEI/MEID/Subscriber ที่แอปโคลนเห็นมาจาก hash ของชื่อแพ็กเกจโฮสต์ (`ITelephonyManagerProxy`) เป็นค่าคงที่ ไม่ใช่ค่าจริงของเครื่อง ผมคงไว้เพราะแอปบน Android 10+ อ่านค่าจริงไม่ได้อยู่แล้ว และการถอดอาจทำให้เกิด `SecurityException` ในแอป ถ้าต้องการให้ถอดเป็นอีกงานแยก
4. สวิตช์ "ปิด FLAG_SECURE" (`disable_flag_secure`) ยังอยู่ ค่าเริ่มต้นปิด เป็นการลดความปลอดภัยของแอปที่ใช้ FLAG_SECURE เมื่อเปิด
5. `SimpleCrashFix` กลืน exception บางประเภทเพื่อไม่ให้โปรเซสแครช (พฤติกรรมเดิมของ upstream) ผมไม่ได้แก้
6. ค้นหามีเฉพาะในหน้า "จัดการ Space" (ข้าม Space ทั้งหมด) ไม่ได้เพิ่มช่องค้นหาในตารางแอปของแต่ละ Space
7. "กลุ่ม" คือการจัดกลุ่ม **Space** ไม่ใช่กลุ่มของแอปภายใน Space
8. ไม่ได้ถอดสิทธิ์ที่ Bcore ประกาศไว้จำนวนมาก (กล้อง ไมค์ ตำแหน่ง ฯลฯ) เพราะแอปที่ถูกโคลนจะได้รับสิทธิ์ได้ก็ต่อเมื่อโฮสต์ประกาศไว้ จะลดได้ก็ต่อเมื่อยอมให้แอปบางตัวทำงานไม่ได้
9. TikTok/แอปอื่นที่มีโมดูลตรวจจับสภาพแวดล้อมเสมือนจะทำงานด้วย provider ของตัวเองตามปกติหลังถอดการข้ามออก และอาจปฏิเสธการทำงาน นี่คือผลที่ตามมาจากข้อ 6 ของเงื่อนไข ไม่ใช่บั๊ก
10. APK ลงนามด้วยกุญแจใหม่ที่สร้างขึ้นสำหรับงานนี้ ต่างจากกุญแจของ release เดิมของผู้พัฒนา → **ติดตั้งทับ MaxCloner รุ่นเดิมไม่ได้** ต้องถอนรุ่นเดิมก่อน (ข้อมูลโคลนในรุ่นเดิมจะหายตอนถอน) ให้สำรองไฟล์ keystore ที่ส่งมอบไว้
