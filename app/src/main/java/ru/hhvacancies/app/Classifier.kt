package ru.hhvacancies.app

import java.util.regex.Pattern

/**
 * Порт classify(), norm(), salary_text() из hh_parser.py.
 * Вместо \b и \w используются явные Unicode-классы, чтобы поведение
 * совпадало на JVM (тесты) и на Android (ICU) и с Python 3 re.
 */
object Classifier {
    private const val W = "[\\p{L}\\p{N}_]"
    private const val B = "(?:(?<=$W)(?!$W)|(?<!$W)(?=$W))"

    private fun rx(p: String): Pattern =
        Pattern.compile(p.replace("\\b", B), Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE)

    private val JUNIOR = rx("\\bjunior\\b|\\bjr\\b|стаж[её]р|младш|\\bintern(ship)?\\b")
    private val INTERN = rx("стаж[её]р|стажиров|\\bintern(ship)?\\b")
    private val HANDS = rx("монтажник|слаботоч|\\bскс\\b|\\bцод\\b|\\bчпу\\b|банкомат|терминал|касс")
    private val ADMIN = rx("devops|\\bsre\\b|системн.*администр|сисадмин|эникей|сетев.*инженер|docker|kubernetes|ci/cd|linux")
    private val AI = rx("vibe|вайб|low[ -]?code|no[ -]?code|\\bai\\b|\\bии\\b|prompt|промпт|n8n|\\bmake\\b")
    private val DEV = rx("frontend|front.end|фронтенд|backend|back.end|бэкенд|бекенд|fullstack|full.stack|фулстек|python|react|javascript|typescript|node\\.?js")
    private val SENIOR = rx("senior|lead|ведущ|руковод|директор|architect|архитектор")
    private val HANDS_ROLE = rx("монтажник|техник|инженер|оператор|наладчик")
    private val NON_WORD = Regex("[^\\p{L}\\p{N}_]+")
    private val SPECIAL = Regex("[+#/]")

    fun lower(s: String?): String = (s ?: "").lowercase().replace('ё', 'е')

    /** norm(): нижний регистр, ё→е, всё кроме букв/цифр/_ → пробел. */
    fun norm(s: String?): String = NON_WORD.replace(lower(s), " ").trim()

    private fun matches(p: Pattern, t: String) = p.matcher(t).find()

    private fun escape(s: String): String = buildString {
        for (c in s) { if ("\\^$.|?*+()[]{}".indexOf(c) >= 0) append('\\'); append(c) }
    }

    /** has_word(): короткие (≤3) и слова с + # / ищутся целиком, остальные — подстрокой по norm(). */
    fun hasWord(word: String, title: String): Boolean {
        val w = lower(word).trim()
        val t = lower(title).trim()
        if (w.length <= 3 || SPECIAL.containsMatchIn(w)) {
            val p = Pattern.compile("(?<![\\p{L}\\p{N}_#+])" + escape(w) + "(?![\\p{L}\\p{N}_#+])")
            return p.matcher(t).find()
        }
        return norm(title).contains(norm(w))
    }

    private fun wordsOk(include: List<String>, exclude: List<String>, title: String): Boolean =
        (include.isEmpty() || include.any { hasWord(it, title) }) && exclude.none { hasWord(it, title) }

    /** Возвращает имя раздела или null, если вакансия не подходит. */
    fun classify(v: Vacancy, config: AppConfig, candidateSection: String? = null): String? =
        decide(v, config, candidateSection).first

    /** То же, что classify(), плюс причина решения (для режима логирования). */
    fun decide(v: Vacancy, config: AppConfig, candidateSection: String? = null): Pair<String?, String> {
        val title = lower(v.name)
        val employer = norm(v.employerName)
        config.excludedEmployers.firstOrNull { employer.contains(norm(it)) }
            ?.let { return null to "работодатель в исключениях («$it»)" }
        val exp = v.experienceId
        val junior = matches(JUNIOR, title)
        val intern = matches(INTERN, title)
        val remote = v.isRemote
        val spb = config.areaId.isNotEmpty() && (v.areaId ?: "None") == config.areaId
        if (remote && !config.includeRemote) return null to "удалёнка выключена в настройках"
        if (!remote && !spb) return null to "не удалённо и не в регионе ${config.areaId} (регион ${v.areaId})"
        val hands = matches(HANDS, title)
        val admin = matches(ADMIN, title)
        config.excludeTitleWords.firstOrNull { hasWord(it, title) }?.let { return null to "исключено словом «$it» в названии" }
        if (config.includeTitleWords.isNotEmpty() && config.includeTitleWords.none { hasWord(it, title) })
            return null to "нет обязательных слов в названии"
        val ai = matches(AI, title)
        val generic = title.contains("программист")
        val dev = matches(DEV, title)
        val senior = matches(SENIOR, title)
        for (section in config.sections) {
            if (!wordsOk(section.includeTitleWords, section.excludeTitleWords, title)) continue
            val kind = section.kind
            val allowed = exp != null && exp in section.allowedExperience
            if (kind == "admin" && (hands || admin)) {
                if (hands && (!spb || !matches(HANDS_ROLE, title))) continue
                if (allowed || intern) return section.name to "ok"
            } else if (!(hands || admin)) {
                if (kind == "ai" && ai && allowed && !senior) return section.name to "ok"
                if (kind == "development" && !ai && allowed) {
                    if (generic && !senior) return section.name to "ok"
                    if (dev && (exp == "noExperience" || (exp == "between1And3" && junior))) return section.name to "ok"
                }
            }
            if (kind == "custom" && candidateSection == section.name && allowed) return section.name to "ok"
        }
        val why = buildList {
            add("опыт ${exp ?: "не указан"}")
            if (senior) add("senior/lead в названии")
            if (hands) add("ручная работа" + if (!spb) " вне региона" else "")
        }.joinToString(", ")
        return null to "не подошёл ни один раздел ($why)"
    }

    private fun fmt(n: Number): String {
        val d = n.toDouble()
        val s = if (d == Math.floor(d) && !d.isInfinite()) String.format(java.util.Locale.US, "%,d", d.toLong())
        else String.format(java.util.Locale.US, "%,.1f", d)
        return s.replace(',', ' ')
    }

    /** salary_text(). */
    fun salaryText(s: Salary?): String {
        if (s == null) return "не указана"
        val lo = s.from; val hi = s.to
        val amount = when {
            lo != null && hi != null -> "${fmt(lo)}–${fmt(hi)}"
            lo != null -> "от ${fmt(lo)}"
            hi != null -> "до ${fmt(hi)}"
            else -> "не указана"
        }
        val tail = when (s.gross) { true -> " до налогов"; false -> " на руки"; null -> "" }
        return ("$amount ${s.currency}$tail").trim()
    }
}
