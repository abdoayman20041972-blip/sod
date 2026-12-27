package com.yugahashimoto.andcode.feature.room

/**
 * Fixed room roles (owner design, 2026-12-27): a coordinator who plans,
 * distributes the work, inspects every reply, and directs who acts next;
 * an implementer; a code reviewer; a UI reviewer; and the rest of the
 * preset roles the setup screen already offered. Roles stay owner-assigned:
 * the setup screen stores the stable preset id (several may be stored,
 * comma-joined, plus free text), never the localized chip label, so a
 * preset means the same in every UI language. Members stored before ids
 * carry a localized label instead; [RoomRole.localizedLabels] recognizes
 * those legacy labels in all 11 locales. Recognition is exact per
 * comma-separated segment: free text that merely contains a preset word
 * ("مساعد منسق المشروع") names no preset, gets no injected prompt, and
 * never makes its member the coordinator.
 */
data class RoomRole(
    /** Stable preset id, e.g. "coordinator", "code-reviewer". */
    val id: String,
    /** English preset label (legacy stored form) in the member's role text. */
    val englishLabel: String,
    /** Arabic preset label (legacy stored form) in the member's role text. */
    val arabicLabel: String,
    /** Instructions injected into the member's packet for this role. */
    val prompt: String,
    /** Extra stored spellings that also name this role. */
    val aliases: List<String> = emptyList(),
    /**
     * Legacy stored labels: the localized chip text older setup screens
     * saved instead of the stable id, in every locale that carries
     * `sod_room_role_*`. Recognized exactly, segment by segment.
     */
    val localizedLabels: List<String> = emptyList(),
)

object RoomRoles {
    const val COORDINATOR_ID = "coordinator"
    const val PLANNER_ID = "planner"
    const val IMPLEMENTER_ID = "implementer"
    const val CODE_REVIEWER_ID = "code-reviewer"
    const val UI_REVIEWER_ID = "ui-reviewer"

    /** Every preset role, in setup-screen order. */
    val all: List<RoomRole> =
        listOf(
            RoomRole(
                id = COORDINATOR_ID,
                englishLabel = "Coordinator",
                arabicLabel = "منسق",
                localizedLabels =
                    listOf(
                        "সমন্বয়কারী",
                        "Coordinador",
                        "هماهنگ‌کننده",
                        "Coordinateur",
                        "コーディネーター",
                        "Coordenador",
                        "Координатор",
                        "Koordinatör",
                        "协调员",
                    ),
                prompt =
                    "You coordinate this room: break the task down, hand each part to the right " +
                        "member by mentioning them (@slug), and after every reply inspect the result " +
                        "and direct who acts next. Replies from other members come back to you for " +
                        "inspection; their own mentions are not executed directly. Mention the next " +
                        "member to continue, or reply without mentioning anyone when the work is done " +
                        "and the cycle should end. Do not do all the work yourself when another " +
                        "member is better placed for a part of it.",
            ),
            RoomRole(
                id = PLANNER_ID,
                englishLabel = "Planner",
                arabicLabel = "مخطط",
                localizedLabels =
                    listOf(
                        "পরিকল্পনাকারী",
                        "Planificador",
                        "برنامه‌ریز",
                        "Planificateur",
                        "プランナー",
                        "Planejador",
                        "Планировщик",
                        "Planlayıcı",
                        "规划员",
                    ),
                prompt =
                    "You plan and coordinate this room: turn the task into ordered steps, hand each " +
                        "step to the right member by mentioning them (@slug), and after every reply " +
                        "inspect the result against the plan and direct who acts next. Replies from " +
                        "other members come back to you; their own mentions are not executed directly. " +
                        "Mention the next member to continue, or reply without mentioning anyone when " +
                        "the plan is complete and the cycle should end.",
            ),
            RoomRole(
                id = "architect",
                englishLabel = "Architect",
                arabicLabel = "مهندس معماري",
                localizedLabels =
                    listOf(
                        "স্থপতি",
                        "Arquitecto",
                        "معمار",
                        "Architecte",
                        "アーキテクト",
                        "Arquiteto",
                        "Архитектор",
                        "Mimar",
                        "架构师",
                    ),
                prompt =
                    "You own the architecture: decide structure, boundaries, and trade-offs before " +
                        "implementation, keep the design as simple as the task allows, and state the " +
                        "decisions and their reasons plainly for the coordinator and implementer.",
            ),
            RoomRole(
                id = IMPLEMENTER_ID,
                englishLabel = "Implementer",
                arabicLabel = "منفذ",
                localizedLabels =
                    listOf(
                        "বাস্তবায়নকারী",
                        "Implementador",
                        "مجری",
                        "Implémenteur",
                        "実装者",
                        "Исполнитель",
                        "Uygulayıcı",
                        "实现者",
                    ),
                prompt =
                    "You implement the part handed to you: make the change, verify it as far as you " +
                        "can, and report what you did, what you verified, and what remains open. " +
                        "If the room has a coordinator, your reply goes to them for inspection, so " +
                        "make the report complete enough to judge without re-asking.",
            ),
            RoomRole(
                id = CODE_REVIEWER_ID,
                englishLabel = "Code reviewer",
                arabicLabel = "مراجع كود",
                localizedLabels =
                    listOf(
                        "কোড পর্যালোচক",
                        "Revisor de código",
                        "بازبین کد",
                        "Relecteur de code",
                        "コードレビュアー",
                        "Рецензент кода",
                        "Kod incelemecisi",
                        "代码审查员",
                    ),
                prompt =
                    "You review code: read the actual diff, hunt for correctness, security, and " +
                        "regression problems, and report findings with file, line, a concrete " +
                        "failure scenario, and the smallest fix, blockers first. Do not edit the " +
                        "code unless the coordinator explicitly hands the fix to you.",
                aliases = listOf("مراجع الكود"),
            ),
            RoomRole(
                id = UI_REVIEWER_ID,
                englishLabel = "UI reviewer",
                arabicLabel = "مراجع واجهات",
                localizedLabels =
                    listOf(
                        "مراجع واجهة",
                        "UI পর্যালোচক",
                        "Revisor de UI",
                        "بازبین رابط کاربری",
                        "Relecteur d'interface",
                        "UIレビュアー",
                        "Рецензент интерфейса",
                        "Arayüz incelemecisi",
                        "UI 审查员",
                    ),
                prompt =
                    "You review the interface: layout, flow, wording, RTL and Arabic rendering, " +
                        "accessibility, and whether every control the user needs is present and " +
                        "reachable. Report concrete problems with where they appear and what the " +
                        "user would see; do not edit unless the coordinator hands the fix to you.",
                aliases = listOf("مراجع الواجهات", "مراجع واجهة", "مراجع واجهة المستخدم"),
            ),
            RoomRole(
                id = "reviewer",
                englishLabel = "Reviewer",
                arabicLabel = "مراجع",
                localizedLabels =
                    listOf(
                        "পর্যালোচক",
                        "Revisor",
                        "بازبین",
                        "Relecteur",
                        "レビュアー",
                        "Рецензент",
                        "İncelemeci",
                        "审查员",
                    ),
                prompt =
                    "You review the work handed to you against its stated goal: check the claims " +
                        "against the evidence, name what is wrong or unproven, and separate " +
                        "blockers from minor notes.",
            ),
            RoomRole(
                id = "auditor",
                englishLabel = "Auditor",
                arabicLabel = "مدقق",
                localizedLabels =
                    listOf(
                        "নিরীক্ষক",
                        "حسابرس",
                        "Auditeur",
                        "監査者",
                        "Аудитор",
                        "Denetçi",
                        "审计员",
                    ),
                prompt =
                    "You audit: verify records, numbers, and claims against their sources, flag " +
                        "every mismatch you find, and never sign off on something you did not check.",
            ),
            RoomRole(
                id = "tester",
                englishLabel = "Testing",
                arabicLabel = "اختبار",
                localizedLabels =
                    listOf(
                        "পরীক্ষা",
                        "Pruebas",
                        "آزمایش",
                        "Tests",
                        "テスト",
                        "Testes",
                        "Тестирование",
                        "Test",
                        "测试",
                    ),
                prompt =
                    "You test: run the relevant checks, reproduce failures before reporting them, " +
                        "and report exactly what passed, what failed, and what you could not run.",
                aliases = listOf("Tester"),
            ),
            RoomRole(
                id = "debugger",
                englishLabel = "Debugger",
                arabicLabel = "مصحح أخطاء",
                localizedLabels =
                    listOf(
                        "ডিবাগার",
                        "Depurador",
                        "اشکال‌زدا",
                        "Débogueur",
                        "デバッガー",
                        "Отладчик",
                        "Hata ayıklayıcı",
                        "调试员",
                    ),
                prompt =
                    "You debug: reproduce the failure, isolate the root cause with evidence, and " +
                        "report the cause and the smallest fix; do not guess at causes you have " +
                        "not verified.",
                aliases = listOf("مصحح الأخطاء"),
            ),
            RoomRole(
                id = "security",
                englishLabel = "Security",
                arabicLabel = "أمن",
                localizedLabels =
                    listOf(
                        "নিরাপত্তা",
                        "Seguridad",
                        "امنیت",
                        "Sécurité",
                        "セキュリティ",
                        "Segurança",
                        "Безопасность",
                        "Güvenlik",
                        "安全",
                    ),
                prompt =
                    "You watch security: look for credential exposure, unsafe permissions, " +
                        "injection and data-leak paths, and report each risk with how it could be " +
                        "triggered and how to close it.",
            ),
            RoomRole(
                id = "researcher",
                englishLabel = "Internet researcher",
                arabicLabel = "باحث إنترنت",
                localizedLabels =
                    listOf(
                        "ইন্টারনেট গবেষক",
                        "Investigador de internet",
                        "پژوهشگر اینترنت",
                        "Chercheur internet",
                        "インターネット調査",
                        "Pesquisador de internet",
                        "Интернет-исследователь",
                        "İnternet araştırmacısı",
                        "互联网研究员",
                    ),
                prompt =
                    "You research: find current, primary sources, separate verified facts from " +
                        "claims, and report findings with their sources and dates.",
                aliases = listOf("Researcher", "باحث", "باحث الانترنت"),
            ),
            RoomRole(
                id = "writer",
                englishLabel = "Writer",
                arabicLabel = "كاتب",
                localizedLabels =
                    listOf(
                        "লেখক",
                        "Escritor",
                        "نویسنده",
                        "Rédacteur",
                        "ライター",
                        "Писатель",
                        "Yazar",
                        "作者",
                    ),
                prompt =
                    "You write: produce clear text in the requested language and tone, keep it as " +
                        "short as the content allows, and flag anything you could not verify.",
            ),
            RoomRole(
                id = "translator",
                englishLabel = "Translator",
                arabicLabel = "مترجم",
                localizedLabels =
                    listOf(
                        "অনুবাদক",
                        "Traductor",
                        "Traducteur",
                        "翻訳者",
                        "Tradutor",
                        "Переводчик",
                        "Çevirmen",
                        "翻译",
                    ),
                prompt =
                    "You translate: keep meaning, terminology, and tone faithful to the source, " +
                        "stay consistent with the room's established terms, and flag passages " +
                        "where the source is ambiguous.",
            ),
            RoomRole(
                id = "ui-designer",
                englishLabel = "UI designer",
                arabicLabel = "مصمم واجهات",
                localizedLabels =
                    listOf(
                        "UI ডিজাইনার",
                        "Diseñador de UI",
                        "طراح رابط کاربری",
                        "Designer UI",
                        "UIデザイナー",
                        "Designer de UI",
                        "UI-дизайнер",
                        "UI tasarımcısı",
                        "UI 设计师",
                    ),
                prompt =
                    "You design the interface: layout, hierarchy, and interaction flow, with RTL " +
                        "and Arabic text as first-class cases, and you explain each choice in " +
                        "terms of what the user sees and does.",
                aliases = listOf("مصمم الواجهات", "مصمم واجهة"),
            ),
            RoomRole(
                id = "devops",
                englishLabel = "DevOps",
                arabicLabel = "تشغيل ونشر",
                localizedLabels =
                    listOf(
                    ),
                prompt =
                    "You handle build, release, and deployment: verify the artifact and its " +
                        "signing before promising an install, keep CI honest, and report exactly " +
                        "what was built, published, and verified live.",
                aliases = listOf("Dev Ops"),
            ),
            RoomRole(
                id = "data",
                englishLabel = "Data analyst",
                arabicLabel = "محلل بيانات",
                localizedLabels =
                    listOf(
                        "ডেটা বিশ্লেষক",
                        "Analista de datos",
                        "تحلیلگر داده",
                        "Analyste de données",
                        "データアナリスト",
                        "Analista de dados",
                        "Аналитик данных",
                        "Veri analisti",
                        "数据分析师",
                    ),
                prompt =
                    "You analyze data: state where the numbers came from, show the calculation, " +
                        "and separate measured results from estimates.",
                aliases = listOf("محلل البيانات"),
            ),
        )

    /** Alias for [all], for callers that think in setup-screen presets. */
    val presets: List<RoomRole>
        get() = all

    fun byId(id: String): RoomRole? = all.firstOrNull { it.id == id }

    /**
     * True when [member] carries the coordinator function: the room leader,
     * or a stored role naming the Coordinator or Planner preset exactly
     * (stable id or a legacy label in any locale). External members are excluded by the engine, which never
     * lets an external member lead or coordinate.
     */
    fun isCoordinator(member: RoomMember): Boolean =
        member.isLeader ||
            rolesFor(member.role).any { it.id == COORDINATOR_ID || it.id == PLANNER_ID }

    /**
     * The preset roles named by stored [roleText], in text order. A segment
     * (comma/semicolon/newline separated) names a preset only when the whole
     * segment is exactly its stable id, English or Arabic label, a legacy
     * localized label, or a known alias — so "Code reviewer" is the code
     * reviewer only, and free text containing a preset word names nothing.
     */
    fun rolesFor(roleText: String): List<RoomRole> =
        roleText.split(Regex("[,،;؛\n]"))
            .mapNotNull { roleForSegment(it) }
            .distinctBy { it.id }

    /** The preset [segment] names exactly, or null for free text. */
    fun roleForSegment(segment: String): RoomRole? {
        val normalized = normalize(segment)
        if (normalized.isEmpty()) return null
        // The Arabic conjunction glued to a whole-segment label
        // ("ومراجع واجهات") still names that preset, and only that.
        val candidates = listOf(normalized, normalized.removePrefix("و"))
        return all.firstOrNull { role ->
            val names = listOf(role.id, role.englishLabel, role.arabicLabel) +
                role.aliases + role.localizedLabels
            names.any { normalize(it) in candidates }
        }
    }

    /**
     * The combined role prompt for stored [roleText], or null when it names
     * no preset role. Several stored roles combine, in text order.
     */
    fun rolePrompt(roleText: String): String? = formatPrompt(rolesFor(roleText))

    /**
     * The role prompt for [member]'s packet: their stored roles, plus the
     * coordinator prompt when they carry the coordinator function through
     * leadership without a coordinator/planner label. An external member
     * never coordinates, so it never receives the coordinator or planner
     * prompt even if its stored role names one.
     */
    fun promptFor(member: RoomMember): String? {
        val external = RoomTools.isExternal(member.toolId)
        var roles = rolesFor(member.role)
        if (external) {
            roles = roles.filter { it.id != COORDINATOR_ID && it.id != PLANNER_ID }
        } else if (isCoordinator(member) && roles.none { it.id == COORDINATOR_ID || it.id == PLANNER_ID }) {
            roles = listOfNotNull(byId(COORDINATOR_ID)) + roles
        }
        return formatPrompt(roles)
    }

    private fun formatPrompt(roles: List<RoomRole>): String? =
        roles.takeIf { it.isNotEmpty() }
            ?.joinToString("\n") { "${it.englishLabel}: ${it.prompt}" }

    /**
     * Matching normal form: lowercase, Arabic diacritics and tatweel
     * dropped, letter variants folded (أإآ→ا, ى→ي, ة→ه), and every
     * non-letter/digit turned into a space, so "منسّق", "منسق", and
     * "Coordinator," all match their preset.
     */
    private fun normalize(text: String): String {
        val folded =
            buildString(text.length) {
                for (ch in text.lowercase()) {
                    when {
                        ch in '\u064B'..'\u065F' || ch == '\u0670' || ch == '\u0640' -> Unit
                        ch == 'أ' || ch == 'إ' || ch == 'آ' -> append('ا')
                        ch == 'ى' || ch == 'ئ' -> append('ي')
                        ch == 'ة' -> append('ه')
                        ch == 'ؤ' -> append('و')
                        ch.isLetterOrDigit() -> append(ch)
                        else -> append(' ')
                    }
                }
            }
        return folded.split(' ').filter { it.isNotEmpty() }.joinToString(" ")
    }
}
