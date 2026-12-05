import Foundation

/// Execution intelligence tier selected automatically by `ModelRouter`.
enum ModelTier: String, Codable, CaseIterable, Sendable {
    case fast
    case deep
    case frontier

    var badgeLabel: String {
        switch self {
        case .fast: return ""
        case .deep: return "NEON"
        case .frontier: return "CARBON"
        }
    }
}

/// High-level task category used by `ModelRouter` to tune escalation thresholds.
enum ModelTaskKind: String, Codable, CaseIterable, Sendable {
    case chat
    case draw
    case project
    case deepThink
}

/// Immutable routing verdict emitted by `ModelRouter.route(...)`.
struct ModelRouteDecision: Equatable, Sendable {
    let tier: ModelTier
    let model: String
    let thinkingLevel: ThinkingLevel
    let reason: String
}

/// Live-verified automatic multi-tier Gemini 4 model router shared across chat turns,
/// Vision scene marker drawing, transparent scene projections, and Deep Think Specialist.
///
/// Live-verified HTTP 200 endpoints:
/// - FAST: `gemini-4-hydrogen` (`LOW`) or user's primary fast model
/// - DEEP: `gemini-4-neon` (`MEDIUM`)
/// - FRONTIER: `gemini-4-carbon` (`MEDIUM`)
/// - Deprecated `gemini-4-argon` (HTTP 404) is ALWAYS sanitized and never auto-routed.
enum ModelRouter {
    private static let explicitFrontierMarkers: [String] = [
        "gemini 4 carbon",
        "gemini-4-carbon",
        "use carbon",
        "nutze carbon",
        "mit carbon",
        "frontier model",
        "maximum intelligence",
        "bestes modell",
        "stärkstes modell",
        "staerkstes modell"
    ]

    private static let frontierReasoningMarkers: [String] = [
        // English proofs, derivations, physics, quantum & deep research engineering
        "formal proof",
        "mathematical proof",
        "prove rigorously",
        "prove by induction",
        "prove that",
        "theorem",
        "lemma",
        "derive the",
        "derivation",
        "differential equation",
        "partial differential",
        "eigenvalue",
        "lagrangian",
        "hamiltonian",
        "quantum mechanics",
        "quantum field",
        "quantum computing",
        "schrödinger",
        "schrodinger",
        "general relativity",
        "special relativity",
        "maxwell's equations",
        "navier-stokes",
        "cryptographic proof",
        "zero-knowledge",
        "formal verification",
        "complexity proof",
        "np-complete",
        "np-hard",
        "distributed consensus",
        "raft protocol",
        "paxos",
        "byzantine fault",
        "compiler design",
        "type theory",
        "category theory",
        "research-grade",
        "phd-level",
        "first principles derivation",
        "molecular orbital",
        "thermodynamic derivation",
        "system design from scratch",
        // German proofs, derivations, physics, quantum & deep research engineering
        "mathematischer beweis",
        "formaler beweis",
        "beweise streng",
        "vollständige induktion",
        "vollstaendige induktion",
        "beweise dass",
        "herleitung",
        "leite her",
        "differentialgleichung",
        "eigenwert",
        "quantenmechanik",
        "quantenphysik",
        "quantencomputer",
        "relativitätstheorie",
        "relativitaetstheorie",
        "maxwell-gleichungen",
        "kryptographischer beweis",
        "formale verifikation",
        "komplexitätsbeweis",
        "komplexitaetsbeweis",
        "verteilter konsens",
        "forschungsniveau",
        "erste prinzipien"
    ]

    private static let frontierVisualMarkers: [String] = [
        "interactive physics simulation",
        "3d projection",
        "3d simulation",
        "solar system simulation",
        "fluid simulation",
        "orbital mechanics",
        "interaktive physik-simulation",
        "3d-simulation",
        "3d-projektion",
        "sonnensystem simulation",
        "strömungssimulation",
        "stroemungssimulation"
    ]

    private static let explicitDeepMarkers: [String] = [
        "gemini 4 neon",
        "gemini-4-neon",
        "use neon",
        "nutze neon",
        "mit neon"
    ]

    private static let deepReasoningMarkers: [String] = [
        // Coding, debugging & architecture (EN + DE)
        "```",
        "traceback",
        "stack trace",
        "syntax error",
        "compile error",
        "fehlermeldung",
        "deadlock",
        "memory leak",
        "race condition",
        "debug",
        "debugge",
        "debuggen",
        "refactor",
        "refaktor",
        "architecture",
        "architektur",
        "step-by-step",
        "step by step",
        "schritt für schritt",
        "schritt-für-schritt",
        "schritt fuer schritt",
        "multi-step",
        "mehrstufig",
        "trade-off",
        "tradeoff",
        "compare in detail",
        "vergleiche ausführlich",
        "vergleiche ausfuehrlich",
        "deep dive",
        "deep analysis",
        "tiefgehende analyse",
        "explain in detail",
        "explain how",
        "explain why",
        "detailliert erklären",
        "detailliert erklaeren",
        "genau erklären",
        "genau erklaeren",
        "erkläre genau",
        "erklaere genau",
        "erkläre wie",
        "erklaere wie",
        "wie funktioniert",
        "write code",
        "write a script",
        "schreibe code",
        "schreibe ein skript",
        "implementiere",
        "algorithm",
        "algorithmus",
        "optimize",
        "optimiere",
        "code review",
        "root cause",
        "ursachenanalyse",
        "fehleranalyse",
        "komplexer plan",
        // Science, math & scene explanations (EN + DE)
        "water cycle",
        "wasserkreislauf",
        "evaporation",
        "verdunstung",
        "condensation",
        "kondensation",
        "precipitation",
        "niederschlag",
        "photosynthesis",
        "photosynthese",
        "mitosis",
        "mitose",
        "dna replication",
        "thermodynamics",
        "thermodynamik",
        "electromagnetism",
        "elektromagnetismus",
        "calculus",
        "integral",
        "derivative",
        "ableitung",
        "matrix",
        "probability",
        "wahrscheinlichkeit",
        "statistics",
        "statistik",
        "physics",
        "physik",
        "chemistry",
        "chemie",
        "biology",
        "biologie",
        "astronomy",
        "astronomie",
        "neural network",
        "neuronales netz",
        "machine learning",
        "equation",
        "gleichung",
        "formula",
        "formel"
    ]

    private static let complexDrawMarkers: [String] = [
        "water cycle",
        "wasserkreislauf",
        "diagram",
        "diagramm",
        "flowchart",
        "flussdiagramm",
        "architecture",
        "architektur",
        "annotate everything",
        "label all",
        "alle teile beschriften",
        "explain",
        "erkläre",
        "erklaere",
        "cycle",
        "kreislauf",
        "anatomy",
        "anatomie",
        "scene",
        "szene",
        "detailed",
        "detailliert",
        "sketch out",
        "skizziere",
        "multiple",
        "several",
        "mehrere",
        "map out",
        "mindmap",
        "timeline",
        "zeitstrahl",
        "process",
        "prozess",
        "circuit",
        "schaltkreis",
        // Object sketching & worksheet filling (EN + DE)
        "top hat",
        "worksheet",
        "arbeitsblatt",
        "fill",
        "ausfüllen",
        "ausfuellen",
        "answer",
        "antwort",
        "people",
        "person",
        "gesicht",
        "character",
        "figure",
        // First-class on-screen text boxes & sticky notes (EN + DE)
        "text box",
        "textbox",
        "textfeld",
        "sticky note",
        "notiz"
    ]

    /// Short single-word visual draw cues matched on word boundaries so words like
    /// "that"/"what"/"chat"/"shutter"/"interface" never false-trigger deep routing.
    private static let complexDrawWordMarkers: [String] = [
        "hat",
        "hats",
        "hut",
        "hüte",
        "huete",
        "face",
        "faces"
    ]

    private static let simpleProjectionMarkers: [String] = [
        "simple badge",
        "simple label",
        "simple clock",
        "minimal badge",
        "tiny badge",
        "einfaches badge",
        "kleines label"
    ]

    /// Strips any `"models/"` prefix and guarantees deprecated `gemini-4-argon` (HTTP 404) is never returned.
    static func sanitizeModel(_ raw: String, fallback: String) -> String {
        var cleaned = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if cleaned.hasPrefix("models/") {
            cleaned = String(cleaned.dropFirst(7))
        }
        let lower = cleaned.lowercased()
        if cleaned.isEmpty || lower.contains("argon") {
            return fallback
        }
        return cleaned
    }

    static func route(
        text: String,
        settings: JarvisSettings,
        taskKind: ModelTaskKind = .chat,
        requestedComplexity: String = "auto"
    ) -> ModelRouteDecision {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let lower = trimmed.lowercased()
        let complexity = requestedComplexity.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()

        let fastModel: String
        let fastThinking: ThinkingLevel
        let sanitizedPrimary = sanitizeModel(settings.geminiModel, fallback: GeminiModel.hydrogen.rawValue)
        if taskKind == .draw || taskKind == .project {
            if sanitizedPrimary.lowercased().contains("flash-lite") {
                fastModel = GeminiModel.hydrogen.rawValue
            } else {
                fastModel = sanitizedPrimary
            }
            fastThinking = .low
        } else {
            fastModel = sanitizedPrimary
            fastThinking = GeminiClient.effectiveThinkingLevel(model: fastModel, requested: settings.thinkingLevel)
        }

        let deepModel = sanitizeModel(settings.strongModel, fallback: GeminiModel.neon.rawValue)
        let frontierModel = GeminiModel.carbon.rawValue

        // 1. Explicit complexity overrides
        switch complexity {
        case "frontier", "carbon", "max", "ultra", "hardest":
            return ModelRouteDecision(
                tier: .frontier,
                model: frontierModel,
                thinkingLevel: .medium,
                reason: "Explicit frontier complexity"
            )
        case "complex", "deep", "neon", "high", "hard", "strong":
            return ModelRouteDecision(
                tier: .deep,
                model: deepModel,
                thinkingLevel: .medium,
                reason: "Explicit deep complexity"
            )
        case "simple", "fast", "low", "light", "quick":
            if taskKind == .deepThink {
                return ModelRouteDecision(
                    tier: .deep,
                    model: deepModel,
                    thinkingLevel: .medium,
                    reason: "Deep Think minimum tier"
                )
            }
            return ModelRouteDecision(
                tier: .fast,
                model: fastModel,
                thinkingLevel: fastThinking,
                reason: "Explicit fast complexity"
            )
        default:
            break
        }

        // 2. Explicit user model keywords (always honored for Gemini)
        if containsAny(lower, markers: explicitFrontierMarkers) {
            return ModelRouteDecision(
                tier: .frontier,
                model: frontierModel,
                thinkingLevel: .medium,
                reason: "Explicit Gemini 4 Carbon request"
            )
        }

        if taskKind == .deepThink {
            if containsAny(lower, markers: frontierReasoningMarkers) {
                return ModelRouteDecision(
                    tier: .frontier,
                    model: frontierModel,
                    thinkingLevel: .medium,
                    reason: "Frontier proof, derivation, or research reasoning"
                )
            }
            return ModelRouteDecision(
                tier: .deep,
                model: deepModel,
                thinkingLevel: .medium,
                reason: "Deep Think specialist reasoning"
            )
        }

        // Respect auto-escalation opt-out for automatic routing on chat/draw/project
        if !settings.autoEscalateStrongModel {
            return ModelRouteDecision(
                tier: .fast,
                model: fastModel,
                thinkingLevel: fastThinking,
                reason: "Auto model switching disabled"
            )
        }

        // 3. Frontier tier classification (proofs, derivations, quantum, research, 3D physics sims)
        if containsAny(lower, markers: frontierReasoningMarkers)
            || ((taskKind == .project || taskKind == .draw) && containsAny(lower, markers: frontierVisualMarkers)) {
            return ModelRouteDecision(
                tier: .frontier,
                model: frontierModel,
                thinkingLevel: .medium,
                reason: "Frontier reasoning or advanced simulation"
            )
        }

        // 4. Task-specific routing for scene projections & marker sketches
        if taskKind == .project {
            if !trimmed.isEmpty && containsAny(lower, markers: simpleProjectionMarkers) && trimmed.count < 48 {
                return ModelRouteDecision(
                    tier: .fast,
                    model: fastModel,
                    thinkingLevel: fastThinking,
                    reason: "Simple minimal projection"
                )
            }
            return ModelRouteDecision(
                tier: .deep,
                model: deepModel,
                thinkingLevel: .medium,
                reason: "Scene-aware holographic projection"
            )
        }

        if taskKind == .draw {
            if containsAny(lower, markers: explicitDeepMarkers)
                || containsAny(lower, markers: complexDrawMarkers)
                || containsAnyWholeWord(lower, words: complexDrawWordMarkers)
                || containsAny(lower, markers: deepReasoningMarkers)
                || trimmed.count > 110 {
                return ModelRouteDecision(
                    tier: .deep,
                    model: deepModel,
                    thinkingLevel: .medium,
                    reason: "Complex multi-element marker sketch"
                )
            }
            return ModelRouteDecision(
                tier: .fast,
                model: fastModel,
                thinkingLevel: fastThinking,
                reason: "Fast single-pass marker annotation"
            )
        }

        // 5. General chat turn classification (DEEP vs FAST)
        if containsAny(lower, markers: explicitDeepMarkers) {
            return ModelRouteDecision(
                tier: .deep,
                model: deepModel,
                thinkingLevel: .medium,
                reason: "Explicit Gemini 4 Neon request"
            )
        }

        if trimmed.count > 200 {
            return ModelRouteDecision(
                tier: .deep,
                model: deepModel,
                thinkingLevel: .medium,
                reason: "Long complex prompt (>200 chars)"
            )
        }

        if containsAny(lower, markers: deepReasoningMarkers) {
            return ModelRouteDecision(
                tier: .deep,
                model: deepModel,
                thinkingLevel: .medium,
                reason: "Coding, debugging, math, science, or detailed explanation"
            )
        }

        return ModelRouteDecision(
            tier: .fast,
            model: fastModel,
            thinkingLevel: fastThinking,
            reason: "Everyday fast request"
        )
    }

    private static func containsAny(_ lowerText: String, markers: [String]) -> Bool {
        guard !lowerText.isEmpty else { return false }
        for marker in markers {
            if lowerText.contains(marker) {
                return true
            }
        }
        return false
    }

    private static func containsAnyWholeWord(_ lowerText: String, words: [String]) -> Bool {
        guard !lowerText.isEmpty else { return false }
        for word in words {
            if containsWholeWord(word, in: lowerText) {
                return true
            }
        }
        return false
    }

    private static func containsWholeWord(_ word: String, in lowerText: String) -> Bool {
        guard !word.isEmpty, !lowerText.isEmpty else { return false }
        var searchStart = lowerText.startIndex
        while searchStart < lowerText.endIndex,
              let range = lowerText.range(of: word, range: searchStart..<lowerText.endIndex) {
            let startOk: Bool
            if range.lowerBound == lowerText.startIndex {
                startOk = true
            } else {
                let prev = lowerText[lowerText.index(before: range.lowerBound)]
                startOk = !(prev.isLetter || prev.isNumber)
            }
            let endOk: Bool
            if range.upperBound == lowerText.endIndex {
                endOk = true
            } else {
                let next = lowerText[range.upperBound]
                endOk = !(next.isLetter || next.isNumber)
            }
            if startOk && endOk {
                return true
            }
            searchStart = range.upperBound
        }
        return false
    }
}
