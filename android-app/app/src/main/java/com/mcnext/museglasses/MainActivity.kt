package com.mcnext.museglasses

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.mcnext.museglasses.muse.MuseConnectService
import com.mcnext.museglasses.muse.MuseGadgetManager
import com.mcnext.museglasses.muse.MuseGadgetStore
import com.mcnext.museglasses.ui.Permissions
import kotlinx.coroutines.*

class MainActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val gadgetMgr by lazy { MuseGadgetManager.getInstance(this) }

    private lateinit var connStatusText: TextView
    private lateinit var gadgetInfoText: TextView
    private lateinit var bridgeInfoText: TextView
    private lateinit var serviceBtn: Button

    private lateinit var replyBoxText: TextView
    private lateinit var queryInput: EditText
    private lateinit var voiceBtn: Button

    private lateinit var sdkTokenInput: EditText
    private lateinit var pairBtn: Button

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.rgb(244, 246, 245))
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(28))
        }
        root.addView(layout)

        // App Header
        layout.addView(TextView(this).apply {
            text = "메모뮤즈 커넥트"
            textSize = 26f
            setTextColor(Color.rgb(18, 35, 28))
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        })
        layout.addView(TextView(this).apply {
            text = "Muse AI ↔ MemoMind 스마트글래스 브리지"
            textSize = 13f
            setTextColor(Color.rgb(95, 112, 105))
            setPadding(0, dp(4), 0, dp(18))
        })

        // Card 1: Connection Status
        val statusCard = createCard(Color.WHITE)
        statusCard.addView(TextView(this).apply {
            text = "Muse 연결 상태"
            textSize = 14f
            setTextColor(Color.rgb(36, 112, 82))
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        })

        connStatusText = TextView(this).apply {
            text = "상태 확인 중..."
            textSize = 20f
            setTextColor(Color.rgb(20, 35, 30))
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(6))
        }
        statusCard.addView(connStatusText)

        gadgetInfoText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.rgb(85, 100, 94))
        }
        statusCard.addView(gadgetInfoText)

        bridgeInfoText = TextView(this).apply {
            text = "로컬 브리지: 127.0.0.1:18790 활성"
            textSize = 13f
            setTextColor(Color.rgb(85, 100, 94))
            setPadding(0, dp(4), 0, dp(14))
        }
        statusCard.addView(bridgeInfoText)

        serviceBtn = Button(this).apply {
            text = "백그라운드 연결 유지 시작"
            setOnClickListener {
                if (MuseConnectService.isRunning) {
                    MuseConnectService.stop(this@MainActivity)
                    Toast.makeText(this@MainActivity, "백그라운드 연결 유지를 중지했습니다.", Toast.LENGTH_SHORT).show()
                } else {
                    try {
                        MuseConnectService.start(this@MainActivity)
                        Toast.makeText(this@MainActivity, "백그라운드 연결 유지가 시작되었습니다.", Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) {
                        Toast.makeText(this@MainActivity, "권한 허용 후 다시 눌러주세요.", Toast.LENGTH_SHORT).show()
                        Permissions.ensure(this@MainActivity)
                    }
                }
                updateState()
            }
        }
        statusCard.addView(serviceBtn)
        layout.addView(statusCard)

        addSpace(layout, 16)

        // Card 2: Ask Muse & Recent Reply
        val askCard = createCard(Color.WHITE)
        askCard.addView(TextView(this).apply {
            text = "Muse 질문 & 최근 답변"
            textSize = 16f
            setTextColor(Color.rgb(20, 35, 30))
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(0, 0, 0, dp(10))
        })

        replyBoxText = TextView(this).apply {
            text = "아직 수신된 Muse 답변이 없습니다."
            textSize = 14f
            setTextColor(Color.rgb(30, 45, 40))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.rgb(241, 246, 243))
                cornerRadius = dp(12).toFloat()
            }
        }
        askCard.addView(replyBoxText)

        addSpace(askCard, 12)

        voiceBtn = Button(this).apply {
            text = "🎙 음성으로 Muse 질문 (안경 표시)"
            setOnClickListener {
                gadgetMgr.activateFromPlugin()
                gadgetMgr.togglePhoneVoiceQuery()
            }
        }
        askCard.addView(voiceBtn)

        addSpace(askCard, 10)

        val textRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        queryInput = EditText(this).apply {
            hint = "텍스트로 질문 입력..."
            isSingleLine = true
        }
        textRow.addView(queryInput, LinearLayout.LayoutParams(0, -2, 1f))

        val sendBtn = Button(this).apply {
            text = "전송"
            setOnClickListener {
                val msg = queryInput.text.toString().trim()
                if (msg.isEmpty()) return@setOnClickListener
                queryInput.setText("")
                scope.launch(Dispatchers.IO) {
                    gadgetMgr.activateFromPlugin()
                    val ok = gadgetMgr.vmClient.sendText(msg)
                    withContext(Dispatchers.Main) {
                        if (!ok) {
                            Toast.makeText(this@MainActivity, "Muse 연결 상태를 확인해 주세요.", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        textRow.addView(sendBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        askCard.addView(textRow)
        layout.addView(askCard)

        addSpace(layout, 16)

        // Card 3: Device Registration (Advanced)
        val regCard = createCard(Color.WHITE)
        regCard.addView(TextView(this).apply {
            text = "기기 등록 관리"
            textSize = 15f
            setTextColor(Color.rgb(20, 35, 30))
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        })

        regCard.addView(TextView(this).apply {
            text = "SDK Token (mgst_...):"
            textSize = 12f
            setTextColor(Color.rgb(95, 110, 104))
        })
        sdkTokenInput = EditText(this).apply {
            setText(MuseGadgetStore.sdkToken(this@MainActivity))
            hint = "mgst_..."
            textSize = 13f
        }
        regCard.addView(sdkTokenInput)

        pairBtn = Button(this).apply {
            text = "1회 BLE 페어링 대기 시작"
            setOnClickListener {
                MuseGadgetStore.setSdkToken(this@MainActivity, sdkTokenInput.text.toString())
                if (gadgetMgr.isPairingAdvertising) {
                    gadgetMgr.stopPairing()
                } else {
                    if (!gadgetMgr.startPairing()) {
                        Toast.makeText(this@MainActivity, "블루투스 및 광고 권한을 확인해 주세요.", Toast.LENGTH_SHORT).show()
                    }
                }
                updateState()
            }
        }
        regCard.addView(pairBtn)

        val utilRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        val importBtn = Button(this).apply {
            text = "인증 가져오기"
            setOnClickListener { showImportDialog() }
        }
        utilRow.addView(importBtn, LinearLayout.LayoutParams(0, -2, 1f))

        val resetBtn = Button(this).apply {
            text = "등록 초기화"
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("가젯 등록 초기화")
                    .setMessage("저장된 Muse 등록 정보를 삭제할까요?")
                    .setPositiveButton("초기화") { _, _ ->
                        gadgetMgr.resetPairing()
                        updateState()
                        Toast.makeText(this@MainActivity, "등록 정보가 초기화되었습니다.", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("취소", null)
                    .show()
            }
        }
        utilRow.addView(resetBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(8) })
        regCard.addView(utilRow)
        layout.addView(regCard)

        setContentView(root)
        Permissions.ensure(this)
        gadgetMgr.start()

        if (MuseGadgetStore.isPaired(this) && !MuseConnectService.isRunning) {
            try {
                MuseConnectService.start(this)
            } catch (_: Exception) {
            }
        }

        scope.launch {
            while (isActive) {
                updateState()
                delay(800)
            }
        }
    }

    private fun updateState() {
        val paired = MuseGadgetStore.isPaired(this)
        val connected = gadgetMgr.vmClient.isConnected()
        val gName = MuseGadgetStore.bleDisplayName(this)

        connStatusText.text = when {
            connected -> "● Muse 연결됨 (${gadgetMgr.uiStatus})"
            paired -> "연결 중... (${gadgetMgr.uiStatus})"
            else -> "미등록 (페어링 필요)"
        }
        connStatusText.setTextColor(
            when {
                connected -> Color.rgb(26, 138, 68)
                paired -> Color.rgb(200, 120, 20)
                else -> Color.rgb(180, 50, 40)
            },
        )
        gadgetInfoText.text = "기기명: $gName  |  등록: ${if (paired) "완료" else "미등록"}"
        bridgeInfoText.text = "MemoMind 브리지: 127.0.0.1:18790 활성"
        serviceBtn.text = if (MuseConnectService.isRunning) "백그라운드 연결 유지 중 (중지)" else "백그라운드 연결 유지 시작"

        replyBoxText.text = gadgetMgr.lastReply.ifBlank { "아직 수신된 Muse 답변이 없습니다." }
        pairBtn.text = if (gadgetMgr.isPairingAdvertising) "BLE 페어링 대기 중지" else "1회 BLE 페어링 대기 시작 ($gName)"
    }

    private fun createCard(bgColor: Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(16).toFloat()
            }
        }
    }

    private fun addSpace(parent: LinearLayout, h: Int) {
        parent.addView(Space(this), LinearLayout.LayoutParams(1, dp(h)))
    }

    private fun showImportDialog() {
        val input = EditText(this).apply {
            hint = "{\"device_id\":\"...\",\"access_token\":\"...\",...}"
            minLines = 3
        }
        AlertDialog.Builder(this)
            .setTitle("가젯 인증 JSON 가져오기")
            .setMessage("등록된 인증 JSON을 붙여넣으세요.")
            .setView(input)
            .setPositiveButton("적용") { _, _ ->
                if (MuseGadgetStore.importJson(this, input.text.toString())) {
                    gadgetMgr.start()
                    updateState()
                    Toast.makeText(this, "인증 정보를 가져왔습니다! VM 연결을 시작합니다.", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "올바른 인증 JSON이 아닙니다.", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
