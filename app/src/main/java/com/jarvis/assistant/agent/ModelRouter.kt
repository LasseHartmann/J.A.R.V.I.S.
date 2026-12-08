package com.jarvis.assistant.agent

enum class ModelTier {
    FAST,
    DEEP,
    FRONTIER
}

enum class TaskKind {
    CHAT,
    DRAW,
    PROJECT,
    DEEP_THINK
}

data class ModelRouteDecision(
    val tier: ModelTier,
    val model: String,
    val thinkingLevel: String,
    val reason: String
) {
    val shortModelTag: String
        get() = when {
            model.contains("carbon", ignoreCase = true) -> "CARBON"
            model.contains("neon", ignoreCase = true) -> "NEON"
            model.contains("hydrogen", ignoreCase = true) -> "HYDROGEN"
            model.contains("flash-lite", ignoreCase = true) -> "FLASH-LITE"
            else -> model.substringAfterLast('/').uppercase().take(12)
        }
}

/**
 * Automatic Multi-Tier Model Router (v5.6.0 -> v6.3.0 Fast-Path Streaming Drawing).
 *
 * Strictly routes to live-verified Gemini 4 tiers:
 * - FAST     -> user's primary model (`gemini-4-hydrogen` LOW for everyday quick marks/sketches/hats/people/objects)
 * - DEEP     -> `gemini-4-neon` (`LOW` for heavy DRAW diagrams/worksheets; `MEDIUM` for CHAT/PROJECT/DEEP_THINK)
 *               — or user's configured strongModel (sanitized away from deprecated `argon`)
 * - FRONTIER -> `gemini-4-carbon` (`MEDIUM`)
 *
 * Deprecated `gemini-4-argon` (HTTP 404) is NEVER auto-routed under any condition.
 */
object ModelRouter {

    private const val LONG_PROMPT_DEEP_THRESHOLD = 200
    private const val SIMPLE_DRAW_MAX_CHARS = 180
    private const val EXTREME_PROJECT_FRONTIER_CHARS = 360

    private fun compileWordPatterns(keywords: List<String>): List<Regex> =
        keywords.map { kw -> Regex("(^|\\b)${Regex.escape(kw)}(\\b|$)", RegexOption.IGNORE_CASE) }

    private val explicitFrontierPatterns = compileWordPatterns(
        listOf(
            "use carbon", "with carbon", "gemini carbon", "gemini 4 carbon", "gemini-4-carbon",
            "nutze carbon", "benutze carbon", "mit carbon", "verwende carbon",
            "think very deeply", "think deeply", "maximum reasoning", "frontier model",
            "denk sehr tief", "denke sehr tief", "sehr tief nachdenken", "maximal tief"
        )
    )

    private val frontierPatterns = compileWordPatterns(
        listOf(
            // Formal proofs & mathematical derivations (EN + DE)
            "prove", "formal proof", "proof of", "proof by", "derive", "derivation",
            "theorem", "lemma", "axiom", "qed", "q.e.d", "induction proof",
            "beweise", "beweisen", "beweis", "herleiten", "herleitung", "induktionsbeweis",
            // Advanced math & physics (EN + DE)
            "quantum", "quanten", "quantenmechanik", "relativity", "relativität", "relativitaet",
            "differential equation", "differential equations", "differentialgleichung",
            "eigenvalue", "eigenvalues", "eigenwert", "eigenwerte", "eigenvector", "eigenvektor",
            "lagrangian", "hamiltonian", "fourier transform", "laplace transform", "tensor calculus",
            "navier-stokes", "schrödinger", "schroedinger", "maxwell equations",
            "stochastic calculus", "riemann", "topology", "topologie", "group theory", "number theory",
            // Deep system design, distributed consensus & security audits (EN + DE)
            "security audit", "sicherheitsaudit", "threat model", "threat modeling", "bedrohungsmodell",
            "penetration test", "zero-day", "cryptographic proof", "kryptographisch",
            "distributed consensus", "byzantine fault", "formal verification", "formale verifikation",
            "deep system design", "end-to-end architecture", "systemarchitektur entwerfen"
        )
    )

    private val deepReasoningPatterns = compileWordPatterns(
        listOf(
            // Coding, debugging, architecture, SQL, regex (EN + DE)
            "debug", "debugge", "debuggen", "refactor", "refaktor", "architect", "architecture", "architektur",
            "algorithm", "algorithmus", "optimize", "optimiere", "optimieren",
            "write a script", "write code", "code review", "stack trace", "exception",
            "sql query", "sql", "regex", "regular expression",
            "kotlin", "python", "typescript", "javascript", "swift", "rust", "c++",
            "microservices", "microservice", "database schema", "api design",
            "schreib ein skript", "schreibe code", "programmiere", "fehlermeldung",
            // Academic, science, explanations & structured planning (EN + DE)
            "explain in detail", "explain how", "why does", "compare and contrast",
            "step by step", "step-by-step", "trade-offs", "tradeoffs", "deep dive",
            "roadmap", "itinerary", "multi-step plan", "design a system", "analyze", "analyse",
            "erkläre", "erklaere", "warum", "wieso", "berechne", "analysiere",
            "ausführlich", "ausfuehrlich", "schritt für schritt", "schritt-für-schritt",
            "vergleiche", "vor- und nachteile", "erstelle einen plan", "reiseplan", "zeitplan", "komplex"
        )
    )

    /**
     * Heavy multi-part scientific diagrams, processes, flowcharts, anatomy, circuits, blueprints,
     * mind maps, infographics, and worksheet filling (EN + DE) — routed to `gemini-4-neon` (`LOW`)
     * for `TaskKind.DRAW`. Everyday quick sketches, marks, hats, people, faces, objects, and sticky
     * notes intentionally stay on fast `gemini-4-hydrogen` (`LOW`) for 2x-3x faster Pass-1 streaming.
     */
    private val complexVisualPatterns = compileWordPatterns(
        listOf(
            // Heavy multi-part scientific diagrams, processes & technical schematics (EN + DE)
            "water cycle", "wasserkreislauf", "carbon cycle", "kohlenstoffkreislauf",
            "project onto", "projiziere", "projection", "projektion",
            "diagram", "diagramm", "flowchart", "flussdiagramm",
            "anatomy", "anatomie", "circuit", "schaltplan", "schaltkreis",
            "schematic", "schema", "blueprint", "bauplan", "blaupause",
            "infographic", "infografik", "cross-section", "querschnitt",
            "mind map", "mindmap", "solar system", "sonnensystem",
            "food chain", "nahrungskette", "photosynthesis", "photosynthese",
            "process", "prozess", "lifecycle", "life cycle", "lebenszyklus",
            "cycle", "kreislauf", "hologram", "hologramm", "stages", "phasen",
            "timeline", "zeitstrahl", "venn diagram", "venn-diagramm",
            "org chart", "organigramm", "periodic table", "periodensystem",
            "cell structure", "zellaufbau",
            // Worksheet & exam filling (EN + DE)
            "worksheet", "arbeitsblatt", "fill in", "fill out", "fill the worksheet",
            "ausfüllen", "ausfuellen", "homework", "hausaufgabe", "hausaufgaben",
            "quiz", "exam", "klausur"
        )
    )

    private val chatDrawPatterns = compileWordPatterns(
        listOf(
            "zeichne ein diagramm", "zeichne ein schaltbild", "zeichne den kreislauf",
            "draw a diagram", "illustrate in detail", "illustriere ausführlich"
        )
    )

    private val simpleDrawMarkPatterns = compileWordPatterns(
        listOf(
            "circle", "underline", "highlight", "point to", "point at", "arrow to",
            "box around", "mark", "umkreise", "unterstreiche", "markiere",
            "zeige auf", "pfeil auf", "einrahmen", "rahmen um", "kreis um"
        )
    )

    fun sanitizeModel(rawModel: String?, fallback: String): String {
        val clean = rawModel?.trim()?.removePrefix("models/").orEmpty()
        if (clean.isBlank()) return fallback
        if (clean.contains("argon", ignoreCase = true)) return fallback
        return clean
    }

    fun route(
        text: String,
        settings: JarvisSettings,
        taskKind: TaskKind = TaskKind.CHAT,
        requestedComplexity: String = "auto"
    ): ModelRouteDecision {
        val cleanText = text.trim()
        val normComplexity = requestedComplexity.trim().lowercase()

        val fastDecision = buildFastDecision(settings, taskKind)
        val deepDecision = buildDeepDecision(settings, taskKind)
        val frontierDecision = buildFrontierDecision()

        // Non-Gemini chat providers stay untouched on FAST
        if (taskKind == TaskKind.CHAT && settings.provider != AiProvider.GEMINI) {
            return ModelRouteDecision(
                tier = ModelTier.FAST,
                model = settings.openAiModel.ifBlank { settings.geminiModel },
                thinkingLevel = settings.thinkingLevel,
                reason = "non_gemini_provider"
            )
        }

        // 1. Explicit complexity overrides
        when (normComplexity) {
            "frontier", "carbon", "max", "extreme" ->
                return frontierDecision.copy(reason = "explicit_complexity_frontier")
            "deep", "complex", "neon", "strong", "high" ->
                return deepDecision.copy(reason = "explicit_complexity_deep")
            "simple", "fast", "quick", "low", "hydrogen" -> {
                return if (taskKind == TaskKind.DEEP_THINK) {
                    deepDecision.copy(reason = "deep_think_minimum_deep")
                } else {
                    fastDecision.copy(reason = "explicit_complexity_simple")
                }
            }
        }

        val hasExplicitFrontier = matchesAny(cleanText, explicitFrontierPatterns)
        val hasFrontierCue = hasExplicitFrontier || matchesAny(cleanText, frontierPatterns)
        val hasDeepReasoningCue = matchesAny(cleanText, deepReasoningPatterns)
        val hasComplexVisualCue = matchesAny(cleanText, complexVisualPatterns)

        return when (taskKind) {
            TaskKind.DEEP_THINK -> {
                if (hasFrontierCue) {
                    frontierDecision.copy(
                        reason = if (hasExplicitFrontier) "explicit_carbon_request" else "frontier_reasoning_cue"
                    )
                } else {
                    deepDecision.copy(reason = "deep_think_default_neon")
                }
            }

            TaskKind.PROJECT -> {
                when {
                    hasFrontierCue || cleanText.length > EXTREME_PROJECT_FRONTIER_CHARS ->
                        frontierDecision.copy(
                            reason = if (hasExplicitFrontier) "explicit_carbon_request" else "frontier_scene_projection"
                        )
                    else ->
                        deepDecision.copy(reason = "project_default_deep_neon")
                }
            }

            TaskKind.DRAW -> {
                val isSimpleMark = cleanText.length < SIMPLE_DRAW_MAX_CHARS &&
                    matchesAny(cleanText, simpleDrawMarkPatterns) &&
                    !hasComplexVisualCue &&
                    !hasFrontierCue
                when {
                    hasFrontierCue ->
                        frontierDecision.copy(
                            reason = if (hasExplicitFrontier) "explicit_carbon_request" else "frontier_draw_cue"
                        )
                    isSimpleMark ->
                        fastDecision.copy(reason = "simple_quick_screen_mark")
                    hasComplexVisualCue || cleanText.length >= SIMPLE_DRAW_MAX_CHARS ->
                        deepDecision.copy(reason = "complex_diagram_or_worksheet")
                    else ->
                        fastDecision.copy(reason = "fast_hydrogen_draw_pass1")
                }
            }

            TaskKind.CHAT -> {
                if (!settings.autoEscalateStrongModel) {
                    return fastDecision.copy(reason = "auto_escalate_disabled")
                }
                val isComplexChat = hasDeepReasoningCue ||
                    hasComplexVisualCue ||
                    matchesAny(cleanText, chatDrawPatterns) ||
                    cleanText.length > LONG_PROMPT_DEEP_THRESHOLD
                when {
                    hasFrontierCue ->
                        frontierDecision.copy(
                            reason = if (hasExplicitFrontier) "explicit_carbon_request" else "frontier_chat_cue"
                        )
                    isComplexChat -> {
                        // Never downgrade a user who manually selected Carbon as primary
                        if (settings.geminiModel.trim().equals(GeminiModel.CARBON.apiId, ignoreCase = true)) {
                            frontierDecision.copy(reason = "preserve_primary_carbon")
                        } else {
                            deepDecision.copy(reason = "deep_chat_reasoning_or_visual")
                        }
                    }
                    else ->
                        fastDecision.copy(reason = "fast_chat_default")
                }
            }
        }
    }

    private fun buildFastDecision(settings: JarvisSettings, taskKind: TaskKind): ModelRouteDecision {
        val rawPrimary = sanitizeModel(settings.geminiModel, GeminiModel.HYDROGEN.apiId)
        val isFlashLite = rawPrimary.contains("flash-lite", ignoreCase = true)

        if (taskKind == TaskKind.DRAW || taskKind == TaskKind.PROJECT) {
            // Everyday fast drawings ALWAYS run on fast gemini-4-hydrogen (never leak slow Neon/Carbon
            // primary settings into quick sketches; complex diagrams/worksheets escalate via buildDeepDecision).
            val visionModel = if (taskKind == TaskKind.DRAW || isFlashLite) {
                GeminiModel.HYDROGEN.apiId
            } else {
                rawPrimary
            }
            val visionThinking = when {
                taskKind == TaskKind.DRAW -> ThinkingLevel.LOW.apiValue
                visionModel.contains("neon", ignoreCase = true) || visionModel.contains("carbon", ignoreCase = true) ->
                    ThinkingLevel.MEDIUM.apiValue
                else -> ThinkingLevel.LOW.apiValue
            }
            return ModelRouteDecision(
                tier = ModelTier.FAST,
                model = visionModel,
                thinkingLevel = visionThinking,
                reason = when {
                    isFlashLite -> "vision_upgraded_to_hydrogen"
                    taskKind == TaskKind.DRAW -> "fast_hydrogen_draw_pass1"
                    else -> "fast_vision_primary"
                }
            )
        }

        val chatThinking = if (isFlashLite) {
            settings.thinkingLevel.trim().ifBlank { ThinkingLevel.MINIMAL.apiValue }
        } else {
            val stored = settings.thinkingLevel.trim()
            if (stored.isBlank() || stored.equals(ThinkingLevel.MINIMAL.apiValue, ignoreCase = true)) {
                GeminiLlmClient.defaultThinkingLevelForModel(rawPrimary)
            } else {
                ThinkingLevel.fromStored(stored).apiValue
            }
        }
        return ModelRouteDecision(
            tier = ModelTier.FAST,
            model = rawPrimary,
            thinkingLevel = chatThinking,
            reason = "fast_primary"
        )
    }

    private fun buildDeepDecision(settings: JarvisSettings, taskKind: TaskKind): ModelRouteDecision {
        val deepModel = sanitizeModel(settings.strongModel, GeminiModel.NEON.apiId)
        val deepThinking = if (taskKind == TaskKind.DRAW) {
            ThinkingLevel.LOW.apiValue
        } else {
            ThinkingLevel.MEDIUM.apiValue
        }
        return ModelRouteDecision(
            tier = ModelTier.DEEP,
            model = deepModel,
            thinkingLevel = deepThinking,
            reason = "deep_neon"
        )
    }

    private fun buildFrontierDecision(): ModelRouteDecision = ModelRouteDecision(
        tier = ModelTier.FRONTIER,
        model = GeminiModel.CARBON.apiId,
        thinkingLevel = ThinkingLevel.MEDIUM.apiValue,
        reason = "frontier_carbon"
    )

    private fun matchesAny(text: String, patterns: List<Regex>): Boolean =
        text.isNotEmpty() && patterns.any { it.containsMatchIn(text) }
}
