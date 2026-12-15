package app.daiyu.android.ui.icons

import app.daiyu.android.R

/** Local assets only. Keep these UI aliases separate from voice routing and provider configuration. */
internal enum class BitmapBrand(val drawable: Int, val monochrome: Boolean, vararg val aliases: String) : ModelMark {
    XIAOMIMIMO(R.drawable.dy_mark_xiaomimimo, true, "mimo", "小米"),
    VOLCENGINE(R.drawable.dy_mark_volcengine, false, "火山方舟", "火山引擎", "bytedance", "字节跳动"),
    HUNYUAN(R.drawable.dy_mark_hunyuan, false, "混元"),
    WENXIN(R.drawable.dy_mark_wenxin, false, "ernie", "qianfan", "千帆", "文心"),
    STEPFUN(R.drawable.dy_mark_stepfun, false, "stepaudio", "阶跃"),
    LONGCAT(R.drawable.dy_mark_longcat, false, "龙猫", "美团"),
    SPARK(R.drawable.dy_mark_spark, false, "iflytek", "sparkdesk", "讯飞", "星火"),
    BAICHUAN(R.drawable.dy_mark_baichuan, false, "百川"),
    YI(R.drawable.dy_mark_yi, true, "零一万物", "zeroone"),
    MISTRAL(R.drawable.dy_mark_mistral, false, "mixtral", "codestral", "magistral", "ministral", "pixtral", "devstral", "voxtral", "mistralai", "密斯特拉"),
    COHERE(R.drawable.dy_mark_cohere, false, "commandr", "commandrplus"),
    PERPLEXITY(R.drawable.dy_mark_perplexity, false, "sonar"),
    ZAI(R.drawable.dy_mark_zai, true, "智谱国际版"),
    AZURE(R.drawable.dy_mark_azure, false, "azureai"),
    SILICONCLOUD(R.drawable.dy_mark_siliconcloud, false, "siliconflow", "硅基流动"),
    OPENROUTER(R.drawable.dy_mark_openrouter, false),
    MODELSCOPE(R.drawable.dy_mark_modelscope, false, "魔搭"),
    GROQ(R.drawable.dy_mark_groq, true, "groqcloud", "orpheus", "playai"),
    NVIDIA(R.drawable.dy_mark_nvidia, false, "nemotron", "英伟达"),
    TOGETHER(R.drawable.dy_mark_together, false, "togetherai"),
    FIREWORKS(R.drawable.dy_mark_fireworks, false, "fireworksai"),
    CEREBRAS(R.drawable.dy_mark_cerebras, false),
    HUGGINGFACE(R.drawable.dy_mark_huggingface, false, "抱抱脸"),
    DEEPINFRA(R.drawable.dy_mark_deepinfra, false),
    AIHUBMIX(R.drawable.dy_mark_aihubmix, false),
    GITHUB(R.drawable.dy_mark_github, true, "githubmodels"),
    NOVITA(R.drawable.dy_mark_novita, false, "novitaai"),
    INFINIGENCE(R.drawable.dy_mark_infinigence, false, "无问芯穹"),
    NEWAPI(R.drawable.dy_mark_newapi, false),
    SUB2API(R.drawable.dy_mark_sub2api, false),
    OLLAMA(R.drawable.dy_mark_ollama, true),
    LMSTUDIO(R.drawable.dy_mark_lmstudio, true),
    VLLM(R.drawable.dy_mark_vllm, false),
    XINFERENCE(R.drawable.dy_mark_xinference, false, "xorbits"),
    OPENWEBUI(R.drawable.dy_mark_openwebui, true),
    CODEX(R.drawable.dy_model_codex, false),
    META(R.drawable.dy_model_meta, false, "llama", "llamaguard", "codellama", "metaai"),
    GEMMA(R.drawable.dy_model_gemma, false, "codegemma", "paligemma", "medgemma", "shieldsgemma"),
    GOOGLE(R.drawable.dy_model_google, false, "imagen", "veo", "lyria", "谷歌"),
    MICROSOFT(R.drawable.dy_model_microsoft, false, "phi", "phimoe", "微软"),
    AI21(R.drawable.dy_model_ai21, true, "jamba"),
    AI2(R.drawable.dy_model_ai2, false, "olmo"),
    INTERNLM(R.drawable.dy_model_internlm, false, "internvl", "internvideo", "书生浦语"),
    BAAI(R.drawable.dy_model_baai, true, "bge", "智源"),
    RWKV(R.drawable.dy_model_rwkv, false),
    LLAVA(R.drawable.dy_model_llava, false),
    JINA(R.drawable.dy_model_jina, true),
    VOYAGE(R.drawable.dy_model_voyage, false, "voyageai"),
    AYA(R.drawable.dy_model_aya, false),
    NOUSRESEARCH(R.drawable.dy_model_nousresearch, true, "hermes"),
    IBM(R.drawable.dy_model_ibm, true, "granite"),
    AWS(R.drawable.dy_model_aws, false, "amazon"),
    BEDROCK(R.drawable.dy_model_bedrock, false),
    DALLE(R.drawable.dy_model_dalle, false),
    SORA(R.drawable.dy_model_sora, false),
    FLUX(R.drawable.dy_model_flux, true),
    MIDJOURNEY(R.drawable.dy_model_midjourney, true),
    STABILITY(R.drawable.dy_model_stability, false, "stablelm", "sdxl", "stableaudio", "stabilityai"),
    KLING(R.drawable.dy_model_kling, false, "可灵"),
    VIDU(R.drawable.dy_model_vidu, false),
    LUMA(R.drawable.dy_model_luma, false),
    RUNWAY(R.drawable.dy_model_runway, true),
    PIKA(R.drawable.dy_model_pika, true),
    IDEOGRAM(R.drawable.dy_model_ideogram, true),
    RECRAFT(R.drawable.dy_model_recraft, true),
    JIMENG(R.drawable.dy_model_jimeng, false, "即梦"),
    COGVIDEO(R.drawable.dy_model_cogvideo, false, "cogvideox"),
    SUNO(R.drawable.dy_model_suno, true),
    UDIO(R.drawable.dy_model_udio, false),
    ELEVENLABS(R.drawable.dy_model_elevenlabs, true, "eleven"),
    FISHAUDIO(R.drawable.dy_model_fishaudio, true),
    ALIBABA(R.drawable.dy_model_alibaba, false, "cosyvoice", "sambert", "paraformer", "sensevoice", "dashscope", "bailian", "tongyi", "百炼", "阿里云", "wan", "wanx", "万相"),
    COPILOT(R.drawable.dy_model_copilot, false),
    COQUI(R.drawable.dy_model_coqui, false, "xtts"),
    PIXVERSE(R.drawable.dy_model_pixverse, false),
    HAILUO(R.drawable.dy_model_hailuo, false, "hailuoai"),
    FAL(R.drawable.dy_model_fal, false),
    BFL(R.drawable.dy_model_bfl, true, "blackforestlabs"),
    VERTEXAI(R.drawable.dy_model_vertexai, false),
    HUAWEI(R.drawable.dy_model_huawei, false, "pangu", "华为", "盘古"),
    LIQUID(R.drawable.dy_model_liquid, true, "lfm"),
    SENSENOVA(R.drawable.dy_model_sensenova, false, "商汤"),
    TII(R.drawable.dy_model_tii, false, "falcon"),
    AI360(R.drawable.dy_model_ai360, false),
    SKYWORK(R.drawable.dy_model_skywork, false, "天工"),
    LING(R.drawable.dy_model_ling, false),
    YUANBAO(R.drawable.dy_model_yuanbao, false, "元宝"),
    ARCEE(R.drawable.dy_model_arcee, false),
}

private val byToken = buildMap<String, BitmapBrand> {
    BitmapBrand.entries.forEach { brand ->
        put(brand.name.lowercase(), brand)
        brand.aliases.forEach { put(it, brand) }
    }
}
private val chineseAliases = byToken.filterKeys { it.first().code > 127 }
private val tokens = Regex("[a-z0-9]+")
private val phraseMatchers = listOf<Pair<String, ModelMark>>(
    "xiaomi[-_ .]?mimo|mi[-_ .]?mo" to BitmapBrand.XIAOMIMIMO,
    "step[-_ ]?(?:[0-9]+|tts|audio|fun|image|video)" to BitmapBrand.STEPFUN,
    "seed[-_ ]?(?:tts|audio|icl|asr|dream|ance|edit|realtime|[0-9]+)" to ModelBrand.DOUBAO,
    "speech[-_ ](?:01|2)|abab[0-9]*" to ModelBrand.MINIMAX,
    "whisper|text-embedding-(?:3|ada)|gpt[0-9]+|o[134]" to ModelBrand.OPENAI,
    "glm[0-9]+|codegeex|cogview" to ModelBrand.ZHIPU,
    "command[-_ ](?:r|a|light|nightly)|embed-(?:english|multilingual)|rerank-v[0-9]+" to BitmapBrand.COHERE,
    "stable[-_ ]?diffusion|sd[-_ ]?3" to BitmapBrand.STABILITY,
    "dall[-_ ]?e" to BitmapBrand.DALLE,
    "fish[-_ .]?(?:speech|audio)" to BitmapBrand.FISHAUDIO,
    "google[-_ ]gemma" to BitmapBrand.GEMMA,
    "z[.]ai" to BitmapBrand.ZAI,
    "hugging[-_ ]face" to BitmapBrand.HUGGINGFACE,
    "lm[-_ ]studio" to BitmapBrand.LMSTUDIO,
    "open[-_ ]webui" to BitmapBrand.OPENWEBUI,
    "new[-_ ]api" to BitmapBrand.NEWAPI,
    "ai[-_ ]hub[-_ ]mix" to BitmapBrand.AIHUBMIX,
    "deep[-_ ]infra" to BitmapBrand.DEEPINFRA,
    "open[-_ ]router" to BitmapBrand.OPENROUTER,
).map { (pattern, brand) ->
    Regex("(?:^|[^a-z0-9])(?:$pattern)(?=[^a-z0-9]|$)") to brand
}

private fun matchMark(raw: String): ModelMark? {
    if (raw.isBlank()) return null
    val text = raw.lowercase()
    // Specific products beat umbrella names, e.g. OpenAI Codex and Google Gemma.
    if (codex.containsMatchIn(text)) return BitmapBrand.CODEX
    byToken[text]?.let { return it }
    vectorBrand(text)?.let { return it }
    if (text == "tts-1" || text == "tts-1-hd") return ModelBrand.OPENAI
    phraseMatchers.firstOrNull { it.first.containsMatchIn(text) }?.let { return it.second }
    if (text.any { it.code > 127 }) chineseAliases.entries.firstOrNull { it.key in text }?.let { return it.value }
    for (token in tokens.findAll(text)) {
        val word = token.value
        byToken[word]?.let { return it }
        // Numeric generations such as Llama3, Gemma4 and MiMo2, not arbitrary substrings.
        val stem = word.trimEnd { it.isDigit() }
        if (stem.length >= 3 && stem != word) byToken[stem]?.let { return it }
    }
    return null
}

private val codex = Regex("(?:^|[^a-z0-9])codex(?:[^a-z0-9]|$)")

/** Resolve the actual model before the display name, gateway namespace or provider fallback. */
internal fun modelMark(modelId: String, displayName: String = modelId, provider: String = ""): ModelMark? {
    val leaf = modelId.substringAfterLast('/')
    matchMark(leaf)?.let { return it }
    if (displayName != modelId) matchMark(displayName)?.let { return it }
    if (leaf != modelId) matchMark(modelId.substringBeforeLast('/').substringAfterLast('/'))?.let { return it }
    return matchMark(provider)
}
