package com.prevalmam.pmsw.rdp

import android.app.*
import android.os.*
import android.content.*
import android.graphics.*
import android.hardware.display.DisplayManager
import android.hardware.usb.*
import android.media.projection.MediaProjectionManager
import android.util.Log
import android.view.*
import android.widget.*
import android.text.InputType
import java.nio.CharBuffer

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var button: Button
    private lateinit var usb: UsbManager
    private var target: UsbDevice? = null
    private var panel: Presentation? = null
    private var grid: Grid? = null
    private var running = false
    private var live: PosePanel? = null
    private var liveSession: LivePose.Session? = null
    private lateinit var preview: Button
    private lateinit var center: Button
    private lateinit var correction: Button
    private lateinit var deskButton: Button
    private lateinit var yawDirection: Button
    private lateinit var rollDirection: Button
    private lateinit var rate60: Button
    private lateinit var rate90: Button
    private lateinit var rate120: Button
    private lateinit var motionButton: Button
    private lateinit var displayManager: DisplayManager
    private var motion = false
    private var lineMode = 0
    private var queuedLineMode = 0
    private lateinit var lineButtons: List<Button>
    private lateinit var shareButton: Button
    private lateinit var trackingButton: Button
    private lateinit var directButton: Button
    private var directRunning=false
    private lateinit var directKeysButton: Button
    private var directKeysEnabled=false
    private lateinit var directMouseButton: Button
    private var mouseCaptured=false
    private var mouseButtons=0
    private var verticalWheel=0f
    private var horizontalWheel=0f

    private fun endMouse() {
        if(!::directMouseButton.isInitialized) return
        if(mouseCaptured) DirectRdp.releaseMouse()
        mouseCaptured=false
        mouseButtons=0
        live?.directSession?.mouseVisible=false
        if(directMouseButton.hasPointerCapture()) directMouseButton.releasePointerCapture()
        directMouseButton.text="RDPマウス：OFF"
    }

    private fun capturedMouse(event: MotionEvent): Boolean {
        val session=live?.directSession ?: return false
        if(!directRunning || !mouseCaptured || !hasWindowFocus()) return false
        if(event.actionMasked==MotionEvent.ACTION_CANCEL) { endMouse();return true }
        if(event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE) &&
            (event.actionMasked==MotionEvent.ACTION_MOVE || event.actionMasked==MotionEvent.ACTION_HOVER_MOVE)) {
            // Pointer capture supplies relative deltas, independently of the phone's screen dimensions.
            for(i in 0 until event.historySize) {
                session.mouseX=(session.mouseX+event.getHistoricalX(i)*1.5f).coerceIn(0f,1919f)
                session.mouseY=(session.mouseY+event.getHistoricalY(i)*1.5f).coerceIn(0f,1079f)
            }
            session.mouseX=(session.mouseX+event.x*1.5f).coerceIn(0f,1919f)
            session.mouseY=(session.mouseY+event.y*1.5f).coerceIn(0f,1079f)
        }
        val previous=mouseButtons
        val buttons=when(event.actionMasked) {
            MotionEvent.ACTION_BUTTON_PRESS -> (event.buttonState or event.actionButton) and 31
            MotionEvent.ACTION_BUTTON_RELEASE -> (event.buttonState and event.actionButton.inv()) and 31
            MotionEvent.ACTION_DOWN -> (event.buttonState and 31).let { if(it==0) MotionEvent.BUTTON_PRIMARY else it }
            MotionEvent.ACTION_UP -> event.buttonState and 31
            else -> event.buttonState and 31
        }
        mouseButtons=buttons
        val logButton=previous!=buttons || event.actionMasked in listOf(
            MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP,MotionEvent.ACTION_BUTTON_PRESS,MotionEvent.ACTION_BUTTON_RELEASE)
        if(logButton)Log.i("PMSW","MOUSE event action="+event.actionMasked+" state="+event.buttonState+
            " changed="+event.actionButton+" forwarded="+buttons+" source="+event.source)
        val x=session.mouseX.toInt(); val y=session.mouseY.toInt()
        if(event.actionMasked==MotionEvent.ACTION_SCROLL) {
            verticalWheel+=event.getAxisValue(MotionEvent.AXIS_VSCROLL)*120f
            horizontalWheel+=event.getAxisValue(MotionEvent.AXIS_HSCROLL)*120f
            val v=verticalWheel.toInt().coerceIn(-255,255)
            val h=horizontalWheel.toInt().coerceIn(-255,255)
            verticalWheel-=v;horizontalWheel-=h
            if(v!=0)DirectRdp.sendMouse(x,y,buttons,v,false)
            if(h!=0)DirectRdp.sendMouse(x,y,buttons,h,true)
        } else {
            val accepted=DirectRdp.sendMouse(x,y,buttons,0,false)
            if(logButton)Log.i("PMSW","MOUSE queued accepted="+accepted)
        }
        return true
    }

    // Some devices deliver button actions through the ordinary activity path even during capture.
    private fun isCapturedMouseEvent(event: MotionEvent): Boolean =
        mouseCaptured && (event.isFromSource(InputDevice.SOURCE_MOUSE) ||
            event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE))

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if(isCapturedMouseEvent(event) && capturedMouse(event))return true
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if(isCapturedMouseEvent(event) && capturedMouse(event))return true
        return super.dispatchGenericMotionEvent(event)
    }

    // Public Android 16.1+ API; reflect only this documented method so the existing
    // compileSdk 32 build and older Android devices remain supported.
    private fun applyKeyboardCapture(enabled: Boolean) {
        if(Build.VERSION.SDK_INT < 36)return
        if(checkSelfPermission("android.permission.CAPTURE_KEYBOARD") !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            if(enabled)Log.w("PMSW","KEYBOARD capture permission unavailable")
            return
        }
        try {
            val attrs=window.attributes
            val setter=WindowManager.LayoutParams::class.java.getMethod(
                "setKeyboardCaptureEnabled",java.lang.Boolean.TYPE)
            setter.invoke(attrs,enabled)
            window.attributes=attrs
            Log.i("PMSW","KEYBOARD native capture requested="+enabled)
        } catch(e:ReflectiveOperationException) {
            if(enabled)Log.w("PMSW","KEYBOARD capture API unavailable: "+e.javaClass.simpleName)
        } catch(e:RuntimeException) {
            if(enabled)Log.w("PMSW","KEYBOARD capture request failed: "+e.javaClass.simpleName)
        }
    }

    private fun setDirectKeys(enabled: Boolean) {
        if(directKeysEnabled && !enabled) DirectRdp.releaseKeys()
        directKeysEnabled=enabled
        applyKeyboardCapture(enabled && directRunning && hasWindowFocus())
        if(::directKeysButton.isInitialized)
            directKeysButton.text=if(enabled) "RDPキーボード：ON" else "RDPキーボード：OFF"
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if(directRunning && directKeysEnabled && event.keyCode==KeyEvent.KEYCODE_Z &&
            event.isCtrlPressed && event.isAltPressed && event.isShiftPressed) {
            if(event.action==KeyEvent.ACTION_DOWN && event.repeatCount==0) {
                endMouse()
                setDirectKeys(false)
                show("RDP入力を解除しました")
            }
            return true
        }
        if(mouseCaptured && event.keyCode==KeyEvent.KEYCODE_ESCAPE) {
            if(event.action==KeyEvent.ACTION_DOWN)endMouse()
            return true
        }
        if(directRunning && directKeysEnabled && hasWindowFocus() &&
            event.device?.isVirtual==false && event.isFromSource(InputDevice.SOURCE_KEYBOARD) &&
            (event.action==KeyEvent.ACTION_DOWN || event.action==KeyEvent.ACTION_UP)) {
            val code=directKeyScanCode(event.scanCode)
            if(code!=0) {
                val accepted=DirectRdp.sendKey(code,event.action==KeyEvent.ACTION_DOWN,event.repeatCount>0)
                if(event.scanCode==125 || event.scanCode==126)
                    Log.i("PMSW","WIN key received down="+(event.action==KeyEvent.ACTION_DOWN)+" accepted="+accepted)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if(!hasFocus) {
            if(directKeysEnabled) DirectRdp.releaseKeys()
            applyKeyboardCapture(false)
            endMouse()
        } else if(directRunning && directKeysEnabled) applyKeyboardCapture(true)
    }
    private var directResult: String?=null
    private fun directDialog() {
        if(directRunning) { stopPreview(); return }
        if(live!=null || running || rateBusy)return
        if(!DirectRdp.available) {
            show("このビルドにはFreeRDP本体がまだありません")
            return
        }
        val layout=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(28,0,28,0) }
        fun field(label: String,type: Int): EditText=EditText(this).also {
            it.hint=label; it.inputType=type; it.isSingleLine=true; it.isSaveEnabled=false; layout.addView(it)
        }
        val host=field("PCのホスト名またはIP",InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val user=field("Windowsユーザー名",InputType.TYPE_CLASS_TEXT)
        val domain=field("ドメイン（必要な場合だけ）",InputType.TYPE_CLASS_TEXT)
        val password=field("Windowsパスワード（保存しません）",InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val pin=field("別経路で確認した証明書SHA-256",InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        val defaults=try { java.io.File(filesDir,"direct-host.txt").readLines() } catch(_:Exception) { emptyList() }
        if(defaults.size==2 && rdpFingerprint(defaults[1])!=null) { host.setText(defaults[0]); pin.setText(defaults[1]) }
        val dialog=AlertDialog.Builder(this).setTitle("FreeRDP直接接続").setView(layout)
            .setNegativeButton("キャンセル",null).setPositiveButton("接続",null).create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val h=host.text.toString().trim()
                val u=user.text.toString().trim()
                val d=domain.text.toString().trim()
                val digest=rdpFingerprint(pin.text.toString())
                if(!h.matches(Regex("[a-zA-Z0-9.:-]{1,253}"))) {host.error="接続先を確認";return@setOnClickListener}
                if(digest==null) {pin.error="SHA-256を確認";return@setOnClickListener}
                if(u.isEmpty() || password.text.isEmpty()) {password.error="ユーザー名とパスワードが必要";return@setOnClickListener}
                val encoded=Charsets.UTF_8.encode(CharBuffer.wrap(password.text))
                val secret=ByteArray(encoded.remaining()).also { encoded.get(it) }
                if(encoded.hasArray()) encoded.array().fill(0)
                password.text.clear()
                dialog.dismiss()
                directConnect(h,u,d,secret,digest)
            }
        }
        dialog.show()
    }
    private fun directConnect(host: String,user: String,domain: String,pass: ByteArray,pin: ByteArray) {
        startPreview(screenTest=true)
        val view=live
        if(view==null) { pass.fill(0);return }
        view.directSession=DirectSession()
        directRunning=true
        directResult=null
        idleExtras()
        directButton.text="FreeRDPを切断"
        DirectRdp.prepare()
        show("RDP接続中。PC側にデスクトップを表示しません")
        Thread {
            val rc=try { DirectRdp.connect(host,user,domain,pass,pin) } catch(_:Exception){-11}
            finally { pass.fill(0) }
            runOnUiThread {
                directRunning=false
                endMouse()
                setDirectKeys(false)
                if(!isDestroyed) {
                    directButton.text="FreeRDP直接接続"
                    val message=when(rc) {
                        -12 -> "証明書が一致しないか、有効期限外のため接続しませんでした"
                        -13 -> "RDP接続失敗。アドレス・接続状態・認証を確認してください"
                        -14 -> "RDPセッションが途切れました"
                        -11 -> "RDPを初期化できませんでした"
                        else -> "RDP接続を終了しました"
                    }
                    if(live===view) { directResult=message; stopPreview() } else show(message)
                    if(rc!=0) Log.i("PMSW","DIRECT RDP state code="+rc)
                    idleExtras()
                }
            }
        }.start()
    }
    private val shareRequest=341
    private var sharing=false

    private fun beginShare() {
        if(sharing) { endShare("画面共有を終了しました"); return }
        if(live!=null || running || rateBusy) return
        startPreview(screenTest=true)
        val view=live ?: return
        sharing=true
        shareButton.text="画面共有を停止"
        idleExtras()
        SharedScreen.finished={ msg -> if(sharing && live===view) endShare(msg,false) }
        SharedScreen.center={ if(sharing && live===view) view.recenter() }
        SharedScreen.toggleTracking={ if(sharing && live===view) {
            val tracking=view.toggleScreenTracking()
            show(if(tracking) "共有：空間に固定" else "共有：画面の中央に表示")
        } }
        show("Androidの確認画面で「1つのアプリ」と Windows App を選択")
        try {
            val manager=getSystemService(MediaProjectionManager::class.java)
            startActivityForResult(manager.createScreenCaptureIntent(),shareRequest)
        } catch(e:Exception) {
            Log.w("PMSW","SHARE picker failed: "+e.javaClass.simpleName)
            endShare("画面共有を始められませんでした")
        }
    }

    override fun onActivityResult(requestCode: Int,resultCode: Int,data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode!=shareRequest || !sharing)return
        if(resultCode!=RESULT_OK || data==null) { endShare("画面共有は許可されませんでした"); return }
        try {
            startForegroundService(Intent(this,ScreenShareService::class.java).putExtra(ScreenShareService.GRANT,data))
        } catch(e:Exception) {
            Log.w("PMSW","SHARE service request failed: "+e.javaClass.simpleName)
            endShare("画面共有を開始できませんでした")
        }
    }

    private fun endShare(message: String, stopServiceNow: Boolean=true) {
        if(!sharing)return
        clearShare(stopServiceNow)
        stopPreview()
        show(message)
    }

    private fun clearShare(stopServiceNow: Boolean) {
        sharing=false
        SharedScreen.finished=null
        SharedScreen.center=null
        SharedScreen.toggleTracking=null
        SharedScreen.bitmap=null
        panel?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        if(stopServiceNow)stopService(Intent(this,ScreenShareService::class.java))
        shareButton.text="Windows Appを3DoF表示"
        idleExtras()
    }

    private fun selectLine(mode: Int) {
        if(running || rateBusy || mode !in 1..3) return
        if(live!=null) {
            queuedLineMode=mode
            stopPreview()
            return
        }
        if(mode==3) {
            startPreview(lineTest=true)
            return
        }
        motion=false
        lineMode=mode
        syncDisplay()
        val p=panel
        if(p==null) { show("グラスの接続を確認してください");return }
        grid=null
        p.setContentView(LineCheck(p.context,mode==2))
        motionButton.text="動く文字で残像を見る"
        show(if(mode==1) "静止の縦線：首を軽く左右に振る" else "横移動の縦線：まず頭を止めて目で追う")
    }
    private var rateBusy = false
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) { syncDisplay() }
        override fun onDisplayRemoved(id: Int) {
            if(panel?.display?.displayId == id) {
                if(sharing)endShare("グラスが切断され、画面共有を終了しました") else stopPreview()
                panel?.dismiss()
                panel=null
                grid=null
            }
            syncDisplay()
        }
        override fun onDisplayChanged(id: Int) { syncDisplay() }
    }

    private fun externalDisplay(): Display? = displayManager
        .getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
        .firstOrNull { it.name.contains("VITURE",true) }

    private fun syncDisplay() {
        val d=externalDisplay() ?: return
        if(panel?.display?.displayId != d.displayId || panel?.isShowing != true) {
            panel?.dismiss()
            try {
                val p=Presentation(this,d)
                if(lineMode in 1..2) {
                    p.setContentView(LineCheck(p.context,lineMode==2))
                    grid=null
                } else if(motion) {
                    p.setContentView(MotionCheck(p.context))
                    grid=null
                } else {
                    grid=Grid(p.context)
                    p.setContentView(grid!!)
                }
                p.show()
                p.window?.insetsController?.hide(WindowInsets.Type.systemBars())
                panel=p
            } catch(e:Exception) { Log.e("PMSW","DISPLAY failure",e); return }
        }
        val w=panel?.window ?: return
        val attr=w.attributes
        if(attr.preferredDisplayModeId!=d.mode.modeId && (d.mode.refreshRate>65f || rateBusy)) {
            attr.preferredDisplayModeId=d.mode.modeId
            w.attributes=attr
        }
        Log.i("PMSW","OUTPUT "+d.mode.physicalWidth+"x"+d.mode.physicalHeight+
            " refresh="+d.mode.refreshRate+" supported="+d.supportedModes.map { it.refreshRate })
    }

    private fun idleExtras() {
        val enabled=live==null && !running && !rateBusy
        rate60.isEnabled=enabled
        rate90.isEnabled=enabled
        rate120.isEnabled=enabled
        motionButton.isEnabled=enabled
        lineButtons.forEach { it.isEnabled=!running && !rateBusy && !sharing }
        shareButton.isEnabled=enabled || sharing
        trackingButton.isEnabled=sharing || directRunning
        directButton.isEnabled=enabled || directRunning
        directKeysButton.isEnabled=directRunning
        directMouseButton.isEnabled=directRunning
    }

    private fun setMotion(enabled: Boolean) {
        if(live!=null || running || rateBusy) return
        syncDisplay()
        val p=panel ?: return
        motion=enabled
        lineMode=0
        if(enabled) {
            grid=null
            p.setContentView(MotionCheck(p.context))
        } else p.setContentView(Grid(p.context).also { grid=it })
        motionButton.text=if(enabled) "動く文字を終了" else "動く文字で残像を見る"
        show(if(enabled) "頭を止めて文字を目で追ってください" else "動く文字テスト終了")
    }

    private fun rate(hz: Int) {
        if(live!=null || running || rateBusy) return
        val device=usb.deviceList.values.firstOrNull { it.vendorId==0x35ca && it.productId==0x1301 }
        if(device==null || !usb.hasPermission(device)) {
            show("グラスの接続とUSB許可を確認してください")
            return
        }
        setMotion(false)
        rateBusy=true
        idleExtras()
        deskButton.isEnabled=false
        button.isEnabled=false
        preview.isEnabled=false
        show("表示切替中。いったんグラスを外してください")
        Thread {
            val rc=requestRate(device,hz)
            runOnUiThread {
                if(!isDestroyed) pollRate(device,hz,rc,0)
            }
        }.start()
    }

    private fun requestRate(device: UsbDevice,hz: Int): Int = try {
        RefreshControl.request(usb,device,hz)
    } catch(e:Exception) { Log.e("PMSW","REFRESH exception",e); -8 }
      catch(e:LinkageError) { Log.e("PMSW","REFRESH JNI",e); -9 }

    private fun pollRate(device: UsbDevice,hz: Int,rc: Int,attempt: Int) {
        if(isDestroyed)return
        syncDisplay()
        val mode=externalDisplay()?.mode
        val current=mode?.refreshRate ?: 0f
        if(attempt>=2 && is1080p(mode) && kotlin.math.abs(current-hz)<1f) {
            finishRate("Androidの出力：${hz}Hz")
        } else if(attempt<10) {
            Handler(Looper.getMainLooper()).postDelayed({ pollRate(device,hz,rc,attempt+1) },500)
        } else if(hz>60) {
            Log.i("PMSW","REFRESH $hz not observed android=$current sdk=$rc, restoring 60")
            Thread {
                val restore=requestRate(device,60)
                runOnUiThread {
                    if(!isDestroyed) waitForRestore(hz,restore,0)
                }
            }.start()
        } else finishRate("切替を確認できません（Android出力 ${current.toInt()}Hz / SDK $rc）")
    }

    private fun is1080p(mode: Display.Mode?): Boolean =
        mode?.physicalWidth==1920 && mode.physicalHeight==1080

    private fun waitForRestore(requested: Int,rc: Int,attempt: Int) {
        if(isDestroyed)return
        syncDisplay()
        val mode=externalDisplay()?.mode
        if(is1080p(mode) && mode!!.refreshRate in 59f..61f && attempt>=2)
            finishRate("$requested Hz未成立。1080p・60Hzに戻しました")
        else if(attempt<10) Handler(Looper.getMainLooper()).postDelayed({ waitForRestore(requested,rc,attempt+1) },500)
        else finishRate("$requested Hz未成立。表示が戻らなければ抜き差ししてください（SDK $rc）")
    }

    private fun finishRate(message: String) {
        Log.i("PMSW","REFRESH result "+message)
        rateBusy=false
        preview.isEnabled=true
        deskButton.isEnabled=true
        button.isEnabled=true
        idleExtras()
        show(message)
    }

    private val action = "com.prevalmam.pmsw.rdp.USB"
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == action) ready()
        }
    }

    private val testAction by lazy { packageName+".DEBUG_STATIC_TEST" }
    private val testReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (BuildConfig.DEBUG && i.action == "$testAction.PREVIEW") { startPreview(); return }
            if (BuildConfig.DEBUG && i.action == "$testAction.RECENTER") { live?.recenter(); return }
            if (BuildConfig.DEBUG && i.action == "$testAction.END_PREVIEW") { stopPreview(); return }
            if (BuildConfig.DEBUG && i.action == "$testAction.SHARE_PICKER") { if(!sharing)beginShare(); return }
            if (BuildConfig.DEBUG && i.action == "$testAction.LINE_STATIC") { selectLine(1); return }
            if (BuildConfig.DEBUG && i.action == "$testAction.LINE_MOVING") { selectLine(2); return }
            if (BuildConfig.DEBUG && i.action == "$testAction.LINE_TRACKED") { selectLine(3); return }
            if (BuildConfig.DEBUG && i.action == "$testAction.MOTION_ON") { setMotion(true); return }
            if (BuildConfig.DEBUG && i.action == "$testAction.MOTION_OFF") { setMotion(false); return }
            if (BuildConfig.DEBUG && i.action == "$testAction.RATE_60") { rate(60); return }
            if (BuildConfig.DEBUG && i.action == "$testAction.RATE_90") { rate(90); return }
            if (BuildConfig.DEBUG && i.action == "$testAction.RATE_120") { rate(120); return }
            if (BuildConfig.DEBUG && i.action == testAction) {
                val d = target
                if (d != null && usb.hasPermission(d)) measure(d)
                else Log.i("PMSW", "SDK test skipped: no authorized USB device")
            }
        }
    }

    private fun show(s: String) {
        status.text = s
        grid?.message = s
        grid?.invalidate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i("PMSW", "START model=${Build.MODEL} api=${Build.VERSION.SDK_INT} version=${BuildConfig.VERSION_NAME}")
        if(BuildConfig.DIRECT_RDP && DirectRdp.available) {
            val initialized=DirectRdp.initialize(filesDir.absolutePath)
            Log.i("PMSW", "DIRECT local FreeRDP initialization=" + initialized)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        status = TextView(this).apply { gravity=Gravity.CENTER; textSize=19f; setTextColor(0xff98f2d9.toInt()) }
        button = Button(this).apply { text="USBを確認"; setOnClickListener { checkUsb(true) } }
        preview=Button(this).apply { text="3DoFテストを開始"; setOnClickListener {
            if(sharing) endShare("画面共有を終了しました") else if(live!=null) stopPreview() else startPreview()
        } }
        center=Button(this).apply { text="正面を合わせる"; isEnabled=false; setOnClickListener {
            if(live?.recenter()==true) show("正面を合わせました")
        } }
        deskButton=Button(this).apply { text="机に置いて横ズレを校正（35秒）"; setOnClickListener { startPreview(true) } }
        correction=Button(this).apply { text="横ズレ補正：オン"; isEnabled=false; setOnClickListener {
            live?.let {
                it.correction=!it.correction
                it.recenter()
                text=if(!it.correction) "横ズレ補正：オフ" else if(it.yawBias != .0656) "横ズレ補正：校正値" else "横ズレ補正：既定値"
            }
        } }
        yawDirection=Button(this).apply { text="左右を反転"; isEnabled=false; setOnClickListener {
            live?.let {
                it.flipYaw=!it.flipYaw
                it.recenter()
                text=if(it.flipYaw) "左右を元に戻す" else "左右を反転"
            }
        } }
        rollDirection=Button(this).apply { text="傾きを反転"; isEnabled=false; setOnClickListener {
            live?.let {
                it.flipRoll=!it.flipRoll
                it.recenter()
                text=if(it.flipRoll) "傾きを元に戻す" else "傾きを反転"
            }
        } }
        rate60=Button(this).apply { text="60Hzを選ぶ"; setOnClickListener { rate(60) } }
        rate90=Button(this).apply { text="90Hzを試す"; setOnClickListener { rate(90) } }
        rate120=Button(this).apply { text="120Hzを試す"; setOnClickListener { rate(120) } }
        motionButton=Button(this).apply { text="動く文字で残像を見る"; setOnClickListener { setMotion(!motion) } }
        shareButton=Button(this).apply { text="Windows Appを3DoF表示"; setOnClickListener { beginShare() } }
        trackingButton=Button(this).apply { text="映像の3DoF切替"; isEnabled=false; setOnClickListener {
            if(directRunning) live?.toggleScreenTracking() else SharedScreen.toggleTracking?.invoke()
        } }
        directButton=Button(this).apply { text="FreeRDP直接接続"; setOnClickListener { directDialog() } }
        directKeysButton=Button(this).apply {
            text="RDPキーボード：OFF"
            isEnabled=false
            setOnClickListener { if(directRunning) setDirectKeys(!directKeysEnabled) }
        }
        directMouseButton=object : Button(this) {
            override fun onPointerCaptureChange(hasCapture: Boolean) {
                super.onPointerCaptureChange(hasCapture)
                if(hasCapture && directRunning && hasWindowFocus()) {
                    mouseCaptured=true
                    mouseButtons=0
                    Log.i("PMSW","MOUSE capture acquired")
                    verticalWheel=0f;horizontalWheel=0f
                    live?.directSession?.let { it.mouseVisible=true;DirectRdp.sendMouse(it.mouseX.toInt(),it.mouseY.toInt(),0,0,false) }
                    text="RDPマウス：ON（Escで解除）"
                } else endMouse()
            }
        }.apply {
            text="RDPマウス：OFF"
            isEnabled=false
            isFocusableInTouchMode=true
            setOnCapturedPointerListener { _,event -> capturedMouse(event) }
            setOnClickListener {
                if(directRunning) {
                    if(mouseCaptured)endMouse() else { requestFocus();requestPointerCapture() }
                }
            }
        }
        lineButtons=listOf("縦線：静止","縦線：横移動","縦線：3DoF").mapIndexed { i,label ->
            Button(this).apply { text=label; setOnClickListener { selectLine(i+1) } }
        }
        setContentView(ScrollView(this).apply { isFillViewport=true; addView(LinearLayout(context).apply {
            orientation=LinearLayout.VERTICAL
            gravity=Gravity.CENTER
            setBackgroundColor(0xff10192b.toInt())
            addView(TextView(context).apply { text="PMSW   /   PRO 2   •   " + BuildConfig.VERSION_NAME; textSize=22f })
            addView(status, -1, 260)
            addView(button)
            addView(preview)
            addView(shareButton)
            if(BuildConfig.DIRECT_RDP) { addView(directButton); addView(directKeysButton); addView(directMouseButton) }
            addView(trackingButton)
            addView(deskButton)
            addView(center)
            addView(correction)
            addView(LinearLayout(context).apply { gravity=Gravity.CENTER; addView(rate60); addView(rate90); addView(rate120) })
            addView(motionButton)
            addView(LinearLayout(context).apply { gravity=Gravity.CENTER; lineButtons.forEach { addView(it) } })
            addView(LinearLayout(context).apply {
                gravity=Gravity.CENTER
                addView(yawDirection)
                addView(rollDirection)
            })
        }) })
        displayManager = getSystemService(DisplayManager::class.java)
        displayManager.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        syncDisplay()
        usb=getSystemService(UsbManager::class.java)
        registerReceiver(receiver,IntentFilter(action))
        if (BuildConfig.DEBUG) registerReceiver(testReceiver, IntentFilter(testAction).apply {
            addAction("$testAction.PREVIEW"); addAction("$testAction.RECENTER"); addAction("$testAction.END_PREVIEW")
            addAction("$testAction.SHARE_PICKER")
            addAction("$testAction.LINE_STATIC"); addAction("$testAction.LINE_MOVING"); addAction("$testAction.LINE_TRACKED")
            addAction("$testAction.MOTION_ON"); addAction("$testAction.MOTION_OFF")
            addAction("$testAction.RATE_60"); addAction("$testAction.RATE_90"); addAction("$testAction.RATE_120")
        }, android.Manifest.permission.DUMP, null)
        checkUsb(false)
    }

    private fun checkUsb(start: Boolean) {
        val d=usb.deviceList.values.firstOrNull { it.vendorId==0x35ca && it.productId==0x1301 }
        target=d
        if(d==null) { show("Pro 2 未検出"); return }
        Log.i("PMSW","USB ${d.productName} interfaces=${d.interfaceCount} permission=${usb.hasPermission(d)}")
        if(!usb.hasPermission(d)) {
            show("USBアクセスを許可してください")
            usb.requestPermission(d,PendingIntent.getBroadcast(this,0,Intent(action).setPackage(packageName),PendingIntent.FLAG_IMMUTABLE))
        } else if(start) measure(d) else ready()
    }

    private fun ready() {
        if(running || live!=null) return
        val ok=target?.let { usb.hasPermission(it) }==true
        Log.i("PMSW","USB granted=$ok")
        button.text=if(ok) "静止試験を開始（約2分半）" else "USBを確認"
        show(if(ok) "VITURE Pro 2   /   USB OK\nスマホで開始をタップ" else "USB 未許可")
    }

    private fun measure(d: UsbDevice) {
        if(running || live!=null || rateBusy) return
        setMotion(false)
        running=true
        idleExtras()

        SdkProbe.cancelled=false
        button.isEnabled=false
        preview.isEnabled=false
        deskButton.isEnabled=false
        show("グラスを動かさないでください")
        Thread {
            val result=try {
                SdkProbe.run(this,usb,d) { msg -> runOnUiThread { show(msg) } }
            } catch(e:UnsatisfiedLinkError) { Log.e("PMSW","native load",e); "SDK load error" } catch(e:Exception) {
                Log.e("PMSW","IMU failure",e)
                "取得失敗  ${e.message}"
            }
            runOnUiThread {
                running=false
                button.isEnabled=true
                preview.isEnabled=true
                deskButton.isEnabled=true
                idleExtras()
                show(result)
            }
        }.start()
    }
    private fun startPreview(calibrate: Boolean = false,lineTest: Boolean = false,screenTest: Boolean=false) {
        if(running || live!=null || rateBusy) return
        setMotion(false)
        val d=target
        val p=panel
        if(d==null || !usb.hasPermission(d) || p==null || !p.isShowing) {
            Log.i("PMSW","LIVE unavailable: verify USB and display")
            show("グラスの接続とUSB許可を確認してください")
            return
        }
        val session = try { LivePose.acquire() } catch(e:LinkageError) {
            Log.e("PMSW","LIVE library",e)
            show("追跡モジュールを起動できませんでした")
            return
        }
        if(session==null) { show("追跡モジュールが終了するまでお待ちください"); return }
        liveSession=session
        val view=PosePanel(p.context).apply { this.lineTest=lineTest; this.screenTest=screenTest }
        if(screenTest)p.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        live=view
        idleExtras()
        p.setContentView(view)
        view.active=true
        if(calibrate) view.startDeskCalibration({ seconds ->
            if(live === view && view.active) show("グラスを机に置いたまま\nあと ${seconds}秒")
        }, { value ->
            if(live === view && view.active) {
                center.isEnabled=true
                correction.isEnabled=true
                yawDirection.isEnabled=true
                rollDirection.isEnabled=true
                correction.text=if(value != null) "横ズレ補正：校正値" else "横ズレ補正：既定値"
                Log.i("PMSW", "DESK CAL " + if(value != null) "ok yawBias=$value" else "rejected")
                show(if(value != null) "校正完了。グラスをかけて\n「正面を合わせる」を押してください"
                     else "静止を確認できず、既定の補正を使います\n再試行するときはテストを終了してください")
            }
        })
        view.invalidate()
        button.isEnabled=false
        preview.text="3DoFテストを終了"
        deskButton.isEnabled=false
        center.isEnabled=!calibrate
        correction.isEnabled=!calibrate
        yawDirection.isEnabled=!calibrate
        rollDirection.isEnabled=!calibrate
        yawDirection.text="左右を反転"
        rollDirection.text="傾きを反転"
        correction.text="横ズレ補正：既定値"
        show(if(calibrate) "グラスを動かさずお待ちください" else "正面を向いて「正面を合わせる」")
        Thread {
            val rc=try { session.run(usb,d) } catch(e:Exception) {
                Log.e("PMSW","LIVE error",e); -1
            } catch(e:LinkageError) {
                Log.e("PMSW","LIVE JNI error",e); -1
            }
            runOnUiThread {
                live=null
                view.active=false
                if(view.screenTest && sharing)clearShare(true)
                if(!isDestroyed) {
                    if(p.isShowing) p.setContentView(Grid(p.context).also { grid=it })
                    button.isEnabled=true
                    preview.isEnabled=true
                    deskButton.isEnabled=true
                    idleExtras()
                    preview.text="3DoFテストを開始"
                    center.isEnabled=false
                    correction.isEnabled=false
                    yawDirection.isEnabled=false
                    rollDirection.isEnabled=false
                    val pending=queuedLineMode
                    queuedLineMode=0
                    if(pending!=0) selectLine(pending)
                    else show(directResult ?: if(rc==0) "3DoFテスト終了" else "追跡を開始できませんでした ($rc)")
                    directResult=null
                }
            }
        }.start()
    }

    private fun stopPreview() {
        endMouse()
        if(directKeysEnabled) setDirectKeys(false)
        live?.let {
            it.active=false
            if(it.directSession!=null && directRunning)DirectRdp.abort()
            yawDirection.isEnabled=false
            rollDirection.isEnabled=false
            liveSession?.cancel()
            preview.isEnabled=false
            center.isEnabled=false
            correction.isEnabled=false
        }
    }
    override fun onPause() {
        endMouse()
        if(directKeysEnabled)DirectRdp.releaseKeys()
        applyKeyboardCapture(false)
        super.onPause()
    }
    override fun onResume() { super.onResume(); Log.i("PMSW","RESUME") }
    override fun onStop() { queuedLineMode=0; if(!sharing)stopPreview(); SdkProbe.cancelled=true; super.onStop() }
    override fun onDestroy() {
        if(sharing)clearShare(true)
        stopPreview()
        SdkProbe.cancelled=true
        if (BuildConfig.DEBUG) unregisterReceiver(testReceiver)
        unregisterReceiver(receiver)
        displayManager.unregisterDisplayListener(displayListener)
        panel?.dismiss()
        super.onDestroy()
    }
}

class Grid(ctx: Context): View(ctx) {
    var message=""
    private val pen=Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) { Log.i("PMSW","GRID ${w}x$h") }
    override fun onDraw(c:Canvas) {
        val x=width/2f; val y=height/2f
        c.drawColor(0xff081323.toInt())
        pen.color=0xff28435a.toInt()
        for(i in -10..10) {
            c.drawLine(x+i*96,0f,x+i*96,height.toFloat(),pen)
            c.drawLine(0f,y+i*96,width.toFloat(),y+i*96,pen)
        }
        pen.color=0xff84fada.toInt()
        pen.strokeWidth=4f
        c.drawLine(x-40,y,x+40,y,pen); c.drawLine(x,y-40,x,y+40,pen)
        pen.strokeWidth=1f
        pen.textAlign=Paint.Align.CENTER
        pen.textSize=34f
        c.drawText("PMSW   /   DISPLAY TEST      ${width} × ${height}",x,y-160,pen)
        pen.textSize=48f
        pen.color=Color.WHITE
        message.lines().forEachIndexed { i,s -> c.drawText(s,x,y+145+i*70,pen) }
    }
}
