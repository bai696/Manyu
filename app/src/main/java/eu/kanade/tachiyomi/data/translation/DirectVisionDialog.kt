package eu.kanade.tachiyomi.data.translation

import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class DirectVisionDialogPanel(
    private val activity: ReaderActivity,
    initial: DirectVisionConfig,
    private val onSaved: (DirectVisionConfig) -> Unit,
    private val onConnected: () -> Unit,
    private val onCleared: () -> Unit,
) {
    private var savedApiKey: String = initial.apiKey
    private var savedBaseUrl: String = initial.baseUrl

    private val baseUrlInput = EditText(activity).apply {
        hint = "Base URL，如 https://dashscope.aliyuncs.com/compatible-mode/v1"
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        setText(initial.baseUrl)
        isSingleLine = true
    }

    private val apiKeyInput = EditText(activity).apply {
        hint = if (savedApiKey.isNotEmpty()) "API Key（已加密保存，留空沿用旧密钥）" else "API Key（Bearer Token）"
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        isSingleLine = true
    }

    private val modelInput = EditText(activity).apply {
        hint = "模型名称，如 qwen3-vl-plus / glm-4.6v / gpt-4o"
        setText(initial.model)
        isSingleLine = true
    }

    private val detectSomRadio = RadioButton(activity).apply {
        id = View.generateViewId()
        text = "编号打标（推荐，本地先找框）"
    }

    private val detectModelRadio = RadioButton(activity).apply {
        id = View.generateViewId()
        text = "模型自猜坐标（兼容回退）"
    }

    private val detectGroup = RadioGroup(activity).apply {
        orientation = RadioGroup.VERTICAL
        addView(detectSomRadio)
        addView(detectModelRadio)
        check(if (initial.detectMode == DirectDetectMode.MODEL_BOX) detectModelRadio.id else detectSomRadio.id)
    }

    private val coordLabel = TextView(activity).apply { text = "坐标格式（仅模型自猜坐标生效）" }

    private val coordNormRadio = RadioButton(activity).apply {
        id = View.generateViewId()
        text = "归一化 0-1000（默认，适配 Qwen/GLM）"
    }

    private val coordPixelRadio = RadioButton(activity).apply {
        id = View.generateViewId()
        text = "绝对像素（原图宽高）"
    }

    private val coordGroup = RadioGroup(activity).apply {
        orientation = RadioGroup.VERTICAL
        addView(coordNormRadio)
        addView(coordPixelRadio)
        check(if (initial.coordMode == DirectCoordMode.PIXEL) coordPixelRadio.id else coordNormRadio.id)
    }

    private val disableThinkingCheck = CheckBox(activity).apply {
        text = "关闭混合思考模式（适配 Qwen/GLM，减少超时）"
        isChecked = initial.disableThinking
    }

    private val concurrencyLabel = TextView(activity)
    private val concurrencyBar = SeekBar(activity).apply {
        max = DirectVisionConfig.MAX_CONCURRENCY - DirectVisionConfig.MIN_CONCURRENCY
        progress = (initial.concurrency - DirectVisionConfig.MIN_CONCURRENCY).coerceIn(0, max)
    }

    private val testButton = Button(activity).apply { text = "测试连接" }
    private val clearButton = Button(activity).apply { text = "清除配置" }
    private val infoView = TextView(activity)

    val rootView: LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(
            TextView(activity).apply {
                text = "支持标准 OpenAI 兼容视觉 API（如阿里云百炼 qwen3-vl-plus、智谱 GLM-4.6V、OpenAI 等）。API Key 在本机加密保存。未命中缓存时直连所配接口并消耗对应额度。"
            },
        )
        addView(baseUrlInput)
        addView(apiKeyInput)
        addView(modelInput)
        addView(TextView(activity).apply { text = "定位模式" })
        addView(detectGroup)
        addView(coordLabel)
        addView(coordGroup)
        addView(disableThinkingCheck)
        addView(concurrencyLabel)
        addView(concurrencyBar)
        addView(
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(testButton)
                addView(clearButton)
            },
        )
        addView(infoView)
    }

    init {
        fun refreshCoordVisibility() {
            val showCoord = detectGroup.checkedRadioButtonId == detectModelRadio.id
            val vis = if (showCoord) View.VISIBLE else View.GONE
            coordLabel.visibility = vis
            coordGroup.visibility = vis
        }
        refreshCoordVisibility()
        detectGroup.setOnCheckedChangeListener { _, _ -> refreshCoordVisibility() }

        fun refreshConcurrencyLabel() {
            val value = concurrencyBar.progress + DirectVisionConfig.MIN_CONCURRENCY
            concurrencyLabel.text = "直连并发上限 $value 页（1–6，自动预译时生效）"
        }
        refreshConcurrencyLabel()
        concurrencyBar.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    refreshConcurrencyLabel()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar) {}
                override fun onStopTrackingTouch(seekBar: SeekBar) {}
            },
        )

        fun refreshApiKeyHint() {
            val currentUrl = baseUrlInput.text.toString().trim()
            val canReuse = savedApiKey.isNotEmpty() &&
                DirectVisionClient.originKey(savedBaseUrl) != null &&
                DirectVisionClient.originKey(savedBaseUrl) == DirectVisionClient.originKey(currentUrl)
            apiKeyInput.hint = when {
                canReuse -> "API Key（已加密保存，留空沿用同站点旧密钥）"
                savedApiKey.isNotEmpty() -> "已更换服务地址，请重新输入对应的 API Key"
                else -> "API Key（Bearer Token）"
            }
        }
        refreshApiKeyHint()
        baseUrlInput.addTextChangedListener(
            object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) = refreshApiKeyHint()
            },
        )

        if (initial.isReady) {
            infoView.text = "已加密保存 · ${initial.model} · 并发上限 ${initial.concurrency}"
        }

        testButton.setOnClickListener {
            val err = validateOrError()
            if (err != null) {
                infoView.text = "【配置校验】$err"
                return@setOnClickListener
            }
            val cfg = readInputConfig()
            testButton.isEnabled = false
            clearButton.isEnabled = false
            infoView.text = "连接测试中…"
            activity.lifecycleScope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        DirectVisionClient().testConnection(cfg)
                    }
                    val saved = withContext(Dispatchers.IO) {
                        VisionPage.saveDirectConfig(activity, cfg, activate = true)
                    }
                    if (!saved) {
                        infoView.text = "【保存失败】本机密钥库不可用，无法安全保存 API Key"
                        return@launch
                    }
                    savedApiKey = cfg.apiKey
                    savedBaseUrl = cfg.baseUrl
                    apiKeyInput.setText("")
                    refreshApiKeyHint()
                    onSaved(cfg)
                    infoView.text = "连接成功并已保存 · ${result.model} · ${result.elapsedMs}ms · 并发上限 ${cfg.concurrency}"
                    onConnected()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    infoView.text = VisionPage.explain(e, "连接测试")
                } finally {
                    testButton.isEnabled = true
                    clearButton.isEnabled = true
                }
            }
        }

        clearButton.setOnClickListener {
            clearButton.isEnabled = false
            testButton.isEnabled = false
            baseUrlInput.setText("")
            apiKeyInput.setText("")
            modelInput.setText("")
            savedApiKey = ""
            savedBaseUrl = ""
            refreshApiKeyHint()
            detectGroup.check(detectSomRadio.id)
            coordGroup.check(coordNormRadio.id)
            disableThinkingCheck.isChecked = true
            concurrencyBar.progress = DirectVisionConfig.DEFAULT_CONCURRENCY - DirectVisionConfig.MIN_CONCURRENCY
            activity.lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) { VisionPage.clearDirectConfig(activity) }
                onCleared()
                infoView.text = if (ok) "已清除直连配置" else "清除失败，请重试"
                clearButton.isEnabled = true
                testButton.isEnabled = true
            }
        }
    }

    fun readInputConfig(): DirectVisionConfig {
        val currentBaseUrl = baseUrlInput.text.toString().trim()
        val enteredKey = apiKeyInput.text.toString().trim()
        val effectiveKey = DirectVisionConfig.resolveEffectiveApiKey(
            enteredKey = enteredKey,
            savedKey = savedApiKey,
            savedBaseUrl = savedBaseUrl,
            currentBaseUrl = currentBaseUrl,
        )
        val detectMode = if (detectGroup.checkedRadioButtonId == detectModelRadio.id) {
            DirectDetectMode.MODEL_BOX
        } else {
            DirectDetectMode.SET_OF_MARK
        }
        val coordMode = if (coordGroup.checkedRadioButtonId == coordPixelRadio.id) {
            DirectCoordMode.PIXEL
        } else {
            DirectCoordMode.NORM_1000
        }
        return DirectVisionConfig(
            baseUrl = currentBaseUrl,
            apiKey = effectiveKey,
            model = modelInput.text.toString().trim(),
            detectMode = detectMode,
            coordMode = coordMode,
            disableThinking = disableThinkingCheck.isChecked,
            concurrency = concurrencyBar.progress + DirectVisionConfig.MIN_CONCURRENCY,
        ).normalized()
    }

    fun validateOrError(): String? {
        val cfg = readInputConfig()
        if (cfg.baseUrl.isBlank()) return "请填写 API Base URL"
        if (cfg.apiKey.isBlank()) {
            val originChanged = savedApiKey.isNotEmpty() &&
                DirectVisionClient.originKey(savedBaseUrl) != DirectVisionClient.originKey(cfg.baseUrl)
            return if (originChanged) {
                "已更换 API 服务地址，为防密钥泄露请重新输入对应的 API Key"
            } else {
                "请填写 API Key"
            }
        }
        if (cfg.model.isBlank()) return "请填写模型名称"
        return try {
            DirectVisionClient().parseAndValidateBaseUrl(cfg.baseUrl)
            null
        } catch (e: DirectVisionException) {
            e.userMessage
        }
    }

    fun showError(message: String) {
        infoView.text = "【配置校验】$message"
    }
}
