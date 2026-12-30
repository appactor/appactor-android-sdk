package com.appactor.screens

import kotlin.math.abs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RuntimeParityTest {
    private val fixture: JsonObject by lazy {
        val stream = javaClass.getResourceAsStream("/runtime-parity-v1.json")
            ?: error("Missing /runtime-parity-v1.json test resource")
        val raw = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        ScreenJson.instance.parseToJsonElement(raw).jsonObject
    }

    @Test
    fun all43FlowsDecodeWithFullParityAndAllComponentTags() {
        val flows = fixture["flows"]!!.jsonArray
        assertEquals(43, flows.size)

        val seenComponentTags = mutableSetOf<String>()
        val seenFlowNames = mutableSetOf<String>()
        var rtlCount = 0
        var shimmerButtons = 0
        var motionNodes = 0
        var sequenceNodes = 0
        var marqueeNodes = 0
        var carouselNodes = 0
        var fullHeightCarouselNodes = 0

        fun walkNode(node: ScreenNode) {
            seenComponentTags.add(node.type)
            if (node.shimmer == true) shimmerButtons += 1
            if (node.motion != null) motionNodes += 1
            if (node.sequence != null) sequenceNodes += 1
            if (node.marquee != null) marqueeNodes += 1
            if (node.carousel != null) {
                carouselNodes += 1
                if (node.carousel.fillsHeight) fullHeightCarouselNodes += 1
            }

            node.child?.let(::walkNode)
            node.children.forEach(::walkNode)

            val cases = node.properties["cases"] as? JsonArray
            cases?.forEach { branch ->
                val childObj = (branch as? JsonObject)?.get("child") as? JsonObject
                if (childObj != null && (childObj["type"] as? JsonPrimitive)?.isString == true) {
                    walkNode(ScreenNodeSerializer.decodeObject(childObj))
                }
            }
            val defaultObj = node.properties["default"] as? JsonObject
            if (defaultObj != null && (defaultObj["type"] as? JsonPrimitive)?.isString == true) {
                walkNode(ScreenNodeSerializer.decodeObject(defaultObj))
            }
            val bgObj = node.properties["background"] as? JsonObject
            if (bgObj != null && (bgObj["type"] as? JsonPrimitive)?.isString == true) {
                seenComponentTags.add(bgObj["type"]!!.jsonPrimitive.content)
            }
        }

        for (entryElem in flows) {
            val entry = entryElem.jsonObject
            val name = entry["name"]!!.jsonPrimitive.content
            seenFlowNames.add(name)
            val expectedLang = entry["language"]!!.jsonPrimitive.content
            val expectedDir = entry["direction"]!!.jsonPrimitive.content
            val flowJson = entry["flow"]!!.jsonObject

            val decoded = ResolvedFlowDecoder.decode(flowJson.toString())
            assertEquals("type for $name", "Flow", decoded.type)
            assertEquals("language for $name", expectedLang, decoded.language)
            assertEquals("direction for $name", expectedDir, decoded.direction)
            assertEquals("entry for $name", flowJson["entry"]!!.jsonPrimitive.content, decoded.entry)
            assertEquals("minSdkVersion for $name", "0.0.1", decoded.minSdkVersion)
            assertEquals("schemaVersion for $name", "1.0", decoded.schemaVersion)
            assertTrue("screens non-empty for $name", decoded.screens.isNotEmpty())
            assertNotNull("entry screen exists for $name", decoded.screenById(decoded.entry))

            if (expectedDir == "rtl") {
                rtlCount += 1
                assertEquals("ar", decoded.language)
            }

            for (screen in decoded.screens) {
                seenComponentTags.add(screen.type)
                screen.header?.let(::walkNode)
                screen.body?.let(::walkNode)
                screen.footer?.let(::walkNode)
            }
            seenComponentTags.add(decoded.type)
        }

        assertEquals(2, rtlCount)
        assertTrue("Expected shimmer node", shimmerButtons >= 1)
        assertTrue("Expected motion nodes", motionNodes >= 1)
        assertTrue("Expected sequence nodes", sequenceNodes >= 10)
        assertTrue("Expected marquee node", marqueeNodes >= 1)
        assertTrue("Expected carousel node", carouselNodes >= 1)
        assertTrue("Expected full-height carousel nodes", fullHeightCarouselNodes >= 2)
        assertTrue(seenFlowNames.contains("synthetic/paywall-match-reminder"))
        assertTrue(seenFlowNames.contains("synthetic/onboarding-bind"))
        assertTrue(seenFlowNames.contains("synthetic/components-parity"))
        assertTrue(
            "Expected >= 40 tags across flows (found ${seenComponentTags.size}: ${seenComponentTags.sorted()})",
            seenComponentTags.size >= 40,
        )

        // Verify unknown future optional fields are tolerated without throwing.
        val firstFlowWithUnknown = buildJsonObject {
            for ((k, v) in flows[0].jsonObject["flow"]!!.jsonObject) {
                put(k, v)
            }
            put("futureOptionalField", "kept-safe")
        }
        val decodedFuture = ResolvedFlowDecoder.decode(firstFlowWithUnknown.toString())
        assertEquals("cta_shimmer_busy", decodedFuture.id)
    }

    @Test
    fun all77ConditionVectorsMatchParity() {
        val unknownSentinel = fixture["unknownSentinel"]!!.jsonPrimitive.content
        val vectors = fixture["conditions"]!!.jsonArray
        assertEquals(77, vectors.size)

        var sawRemovedExperimentScopeError = false
        var sawPackageScope = false
        var sawAnswerIncludes = false
        var sawInvalidIncludesNonAnswer = false

        for (elem in vectors) {
            val vec = elem.jsonObject
            val id = vec["id"]!!.jsonPrimitive.content
            val expr = vec["expr"]!!.jsonPrimitive.content
            val context = ConditionContext.fromJson(vec["context"] as? JsonObject)
            val expected = vec["expected"]!!.jsonObject
            val expectedMatched = expected["matched"]!!.jsonPrimitive.boolean
            val expectedError = (expected["error"] as? JsonPrimitive)?.contentOrNull
            val expectedValueElem = expected["value"]!!

            val actual = ConditionEvaluator.evaluateCondition(expr, context)

            assertEquals("matched for $id ($expr)", expectedMatched, actual.matched)
            assertEquals("error for $id ($expr)", expectedError, actual.error)

            val expectedTruth = when {
                expectedValueElem is JsonPrimitive && expectedValueElem.isString && expectedValueElem.content == unknownSentinel ->
                    ConditionTruthValue.UNKNOWN
                expectedValueElem is JsonPrimitive && expectedValueElem.booleanOrNull == true ->
                    ConditionTruthValue.TRUE
                expectedValueElem is JsonPrimitive && expectedValueElem.booleanOrNull == false ->
                    ConditionTruthValue.FALSE
                else -> fail("Unexpected expected.value for $id: $expectedValueElem")
            }
            assertEquals("value for $id ($expr)", expectedTruth, actual.value)

            if (id == "invalid-removed-experiment-scope") {
                sawRemovedExperimentScopeError = true
                assertNotNull(actual.error)
                assertTrue(actual.error!!.contains("experiment"))
            }
            if (id == "scope-package-null-key") sawPackageScope = true
            if (id == "scope-answer-includes-true") sawAnswerIncludes = true
            if (id == "invalid-includes-non-answer") sawInvalidIncludesNonAnswer = true
        }

        assertTrue(sawRemovedExperimentScopeError)
        assertTrue(sawPackageScope)
        assertTrue(sawAnswerIncludes)
        assertTrue(sawInvalidIncludesNonAnswer)
    }

    @Test
    fun allNavigationInitialStatesAndStepsMatchParity() {
        val nav = fixture["navigation"]!!.jsonObject
        val initialStates = nav["initialStates"]!!.jsonArray
        val steps = nav["steps"]!!.jsonArray
        assertEquals(4, initialStates.size)
        assertEquals(32, steps.size)

        for (elem in initialStates) {
            val vec = elem.jsonObject
            val id = vec["id"]!!.jsonPrimitive.content
            val entryScreenId = vec["entryScreenId"]!!.jsonPrimitive.content
            val opts = vec["options"] as? JsonObject
            val presentation = opts?.get("presentation")?.jsonPrimitive?.contentOrNull
            val underlying = opts?.get("underlyingScreenId")?.jsonPrimitive?.contentOrNull
            val expected = vec["expected"]!!.jsonObject

            val actual = NavigationStateMachine.createNavigationState(entryScreenId, presentation, underlying)
            assertNavState(id, expected, actual)
        }

        val seenErrors = mutableSetOf<String>()
        for (elem in steps) {
            val vec = elem.jsonObject
            val id = vec["id"]!!.jsonPrimitive.content
            val initial = parseNavState(vec["initial"]!!.jsonObject)
            val action = vec["action"]?.takeUnless { it is JsonNull }?.let {
                ScreenJson.instance.decodeFromJsonElement(NavigationAction.serializer(), it)
            }
            val screens = (vec["options"] as? JsonObject)
                ?.get("screens")
                ?.let { it as? JsonObject }
                ?.entries
                ?.associate { (k, v) -> k to v.jsonPrimitive.content }

            val expected = vec["expected"]!!.jsonObject
            val expectedOk = expected["ok"]!!.jsonPrimitive.boolean
            val expectedState = expected["state"]!!.jsonObject

            val result = NavigationStateMachine.stepNavigation(initial, action, screens)
            assertEquals("ok for $id", expectedOk, result.ok)
            assertNavState(id, expectedState, result.state)

            if (expectedOk) {
                val success = result as NavigationStepResult.Success
                val expectedDismissed = expected["dismissedFlow"]?.jsonPrimitive?.booleanOrNull == true
                assertEquals("dismissedFlow for $id", expectedDismissed, success.dismissedFlow)
            } else {
                val failure = result as NavigationStepResult.Failure
                val expectedReason = expected["reason"]!!.jsonPrimitive.content
                assertEquals("reason for $id", expectedReason, failure.reason.wireValue)
                seenErrors.add(failure.reason.wireValue)
            }
        }

        assertEquals(10, seenErrors.size)
        assertEquals(
            NavigationErrorReason.entries.map { it.wireValue }.toSet(),
            seenErrors,
        )
    }

    @Test
    fun allMotionCurvesSampleProgressAndHexColorsMatchParity() {
        val motion = fixture["motionCurves"]!!.jsonObject
        val curves = motion["curves"]!!.jsonArray
        val sampleProgress = motion["sampleProgress"]!!.jsonArray
        val hexColors = motion["interpolateHexColor"]!!.jsonArray

        assertEquals(45, curves.size)
        assertEquals(12, sampleProgress.size)
        assertEquals(9, hexColors.size)

        for (elem in curves) {
            val vec = elem.jsonObject
            val curveName = vec["curve"]!!.jsonPrimitive.content
            val curve = MotionCurve.fromWireValue(curveName) ?: error("Unknown curve $curveName")
            val t = vec["t"]!!.jsonPrimitive.double
            val expected = vec["expected"]!!.jsonPrimitive.double
            val actual = MotionCurves.evaluateCurve(curve, t)
            assertEquals("curve $curveName t=$t", expected, actual, 1e-6)
        }

        for (elem in sampleProgress) {
            val vec = elem.jsonObject
            val id = vec["id"]!!.jsonPrimitive.content
            val params = vec["params"]!!.jsonObject
            val curve = MotionCurve.fromWireValue(params["curve"]!!.jsonPrimitive.content)!!
            val actual = MotionCurves.sampleProgress(
                elapsedMs = params["elapsedMs"]!!.jsonPrimitive.double,
                delayMs = params["delayMs"]!!.jsonPrimitive.double,
                durationMs = params["durationMs"]!!.jsonPrimitive.double,
                curve = curve,
                loop = params["loop"]!!.jsonPrimitive.boolean,
            )
            assertEquals("sampleProgress $id", vec["expected"]!!.jsonPrimitive.double, actual, 1e-6)
        }

        for (elem in hexColors) {
            val vec = elem.jsonObject
            val id = vec["id"]!!.jsonPrimitive.content
            val actual = MotionColorMath.interpolateHexColor(
                fromHex = vec["from"]!!.jsonPrimitive.content,
                toHex = vec["to"]!!.jsonPrimitive.content,
                progress = vec["progress"]!!.jsonPrimitive.double,
            )
            assertEquals("hex $id", vec["expected"]!!.jsonPrimitive.content, actual)
        }
    }

    @Test
    fun all10SequencesSamplesAndStillFramesMatchParity() {
        val sequences = fixture["sequences"]!!.jsonArray
        assertEquals(10, sequences.size)

        var totalSamples = 0
        var totalStill = 0

        for (elem in sequences) {
            val entry = elem.jsonObject
            val name = entry["name"]!!.jsonPrimitive.content
            val model = ScreenJson.instance.decodeFromJsonElement(SequenceModel.serializer(), entry["sequence"]!!)

            val samples = entry["samples"]!!.jsonArray
            assertEquals("samples count for $name", 8, samples.size)
            for (sampleElem in samples) {
                val sampleVec = sampleElem.jsonObject
                val elapsedMs = sampleVec["elapsedMs"]!!.jsonPrimitive.double
                val scheme = MotionColorScheme.fromWireValue(sampleVec["scheme"]!!.jsonPrimitive.content)!!
                val actual = SequenceSampler.sampleSequence(model, elapsedMs, scheme)
                assertSequenceSample("$name @${elapsedMs}ms ($scheme)", sampleVec["expected"]!!.jsonObject, actual)
                totalSamples += 1
            }

            val stills = entry["still"]!!.jsonArray
            assertEquals("still count for $name", 2, stills.size)
            for (stillElem in stills) {
                val stillVec = stillElem.jsonObject
                val scheme = MotionColorScheme.fromWireValue(stillVec["scheme"]!!.jsonPrimitive.content)!!
                val actual = SequenceSampler.sampleStillSequence(model, scheme)
                assertSequenceSample("$name still ($scheme)", stillVec["expected"]!!.jsonObject, actual)
                totalStill += 1
            }
        }

        assertEquals(80, totalSamples)
        assertEquals(20, totalStill)
    }

    @Test
    fun sequenceEdgeCasesNegativeNonLoopAndNullStillPhase() {
        val baseSeq = SequenceModel(
            parts = listOf(
                SequencePart(
                    index = 0,
                    name = "dot",
                    initial = mapOf("opacity" to SequenceValue.Number(0.0)),
                ),
            ),
            phases = listOf(
                SequencePhase(
                    index = 0,
                    name = "fadeIn",
                    startMs = 0.0,
                    endMs = 500.0,
                    tracks = listOf(
                        SequenceTrack(
                            partIndex = 0,
                            property = "opacity",
                            startMs = 0.0,
                            endMs = 500.0,
                            curve = MotionCurve.LINEAR,
                            from = SequenceValue.Number(0.0),
                            to = SequenceValue.Number(1.0),
                        ),
                    ),
                ),
            ),
            totalDurationMs = 500.0,
            loop = false,
            stillPhase = null,
            stillSampleMs = null,
        )

        // Negative elapsedMs clamps to 0.
        val neg = SequenceSampler.sampleSequence(baseSeq, -100.0, MotionColorScheme.LIGHT)
        assertEquals(0.0, neg.elapsedMs, 1e-6)
        assertEquals(0.0, neg.sampleMs, 1e-6)
        assertEquals(0.0, (neg.byName["dot"]!!["opacity"] as SequenceSampleValue.Number).value, 1e-6)

        // Non-looping sequence clamps past totalDurationMs.
        val clamped = SequenceSampler.sampleSequence(baseSeq, 1000.0, MotionColorScheme.LIGHT)
        assertEquals(500.0, clamped.sampleMs, 1e-6)
        assertEquals(1.0, (clamped.byName["dot"]!!["opacity"] as SequenceSampleValue.Number).value, 1e-6)
        assertEquals("fadeIn", clamped.phaseName)

        // Looping sequence with stillPhase == null must NOT modulo-wrap to 0.
        val loopingNullStill = baseSeq.copy(loop = true, stillPhase = null, stillSampleMs = null)
        val wrapped = SequenceSampler.sampleSequence(loopingNullStill, 500.0, MotionColorScheme.LIGHT)
        assertEquals(0.0, wrapped.sampleMs, 1e-6)
        val still = SequenceSampler.sampleStillSequence(loopingNullStill, MotionColorScheme.LIGHT)
        assertEquals(500.0, still.sampleMs, 1e-6)
        assertEquals(1.0, (still.byName["dot"]!!["opacity"] as SequenceSampleValue.Number).value, 1e-6)
        assertEquals("fadeIn", still.phaseName)
    }

    @Test
    fun routeIncludesMatchTemplatesAndFlowStateStoreAreSafeAndExact() {
        val store = FlowStateStore(
            declarations = listOf(
                StateVarDeclaration("enabled", StateVarType.BOOLEAN, JsonPrimitive(true)),
                StateVarDeclaration("count", StateVarType.NUMBER, JsonPrimitive(2)),
                StateVarDeclaration("tier", StateVarType.STRING, JsonPrimitive("free")),
            ),
        )
        store.setChoiceAnswer("goals", listOf("sleep", "focus"))
        store.setFieldAnswer("email", "   \u00A0 ")
        assertEquals("FlowStateStore(redacted)", store.toString())

        val includesSleep = RouteCondition.Question(question = "goals", kind = "choice", test = "includes", value = "sleep")
        val includesRun = RouteCondition.Question(question = "goals", kind = "choice", test = "includes", value = "run")
        val notEqualsAbsent = RouteCondition.Question(question = "missing", kind = "choice", test = "notEquals", value = "a")
        val emailUnanswered = RouteCondition.Question(question = "email", kind = "field", test = "unanswered")

        assertTrue(RouteEvaluator.conditionHolds(includesSleep, store.answerOf(includesSleep)))
        assertFalse(RouteEvaluator.conditionHolds(includesRun, store.answerOf(includesRun)))
        assertFalse(RouteEvaluator.conditionHolds(notEqualsAbsent, store.answerOf(notEqualsAbsent)))
        assertTrue(RouteEvaluator.conditionHolds(emailUnanswered, store.answerOf(emailUnanswered)))

        val target = RouteEvaluator.routeTarget(
            routes = listOf(
                ResolvedRoute(listOf(includesRun), screen = "run_plan"),
                ResolvedRoute(listOf(includesSleep, emailUnanswered), screen = "sleep_plan"),
            ),
            fallbackScreen = "fallback",
            answerOf = store::answerOf,
            context = store.toConditionContext(),
        )
        assertEquals(RouteTarget.Screen("sleep_plan"), target)

        // Store variable typing & reset.
        store.setVar("tier", "pro")
        assertEquals("pro", store.getVar("tier"))
        store.clear()
        assertEquals("free", store.getVar("tier"))
        assertNull(store.getFieldAnswer("email"))
        try {
            store.setVar("count", "not-a-number")
            fail("Expected type mismatch exception")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // Match branch selector: unknown falls through to default.
        val matchNode = ScreenNodeSerializer.decodeObject(
            buildJsonObject {
                put("type", "Match")
                put(
                    "cases",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("when", "state.missing == true")
                                put("child", buildJsonObject { put("type", "Text") })
                            },
                            buildJsonObject {
                                put("when", "state.tier == 'free'")
                                put("child", buildJsonObject { put("type", "Icon") })
                            },
                        ),
                    ),
                )
                put("default", buildJsonObject { put("type", "Spacer") })
            },
        )
        val picked = MatchBranchSelector.selectMatchBranch(matchNode, store.toConditionContext())
        assertTrue(picked is MatchBranchResult.Case)
        assertEquals("Icon", (picked as MatchBranchResult.Case).child?.type)
        val fallbackPicked = MatchBranchSelector.selectMatchBranch(matchNode, ConditionContext())
        assertTrue(fallbackPicked is MatchBranchResult.Default)
        assertEquals("Spacer", (fallbackPicked as MatchBranchResult.Default).child?.type)

        // Template resolver with storeWords.
        val words = StoreWords(free = "gratis", percent = "{value}%", pricePerPeriod = "{price} / {period}", day = StoreWordForms("day", "{count} day", "{count} days"))
        assertEquals("gratis", TextTemplateResolver.resolve("{free}", storeWords = words))
        assertEquals("$9.99 / 7 days", TextTemplateResolver.formatPricePerPeriod("$9.99", TextTemplateResolver.formatPeriod("day", 7, words), words))
        assertEquals("20%", TextTemplateResolver.formatPercent("20", words))
    }

    @Test
    fun actionResultNormalizerEnforcesUrlsAndPreservesDeniedVsCancelled() {
        assertTrue(ActionResultNormalizer.isHttpsUrl("https://appactor.com/terms?x=1#top"))
        assertFalse(ActionResultNormalizer.isHttpsUrl("http://appactor.com/terms"))
        assertFalse(ActionResultNormalizer.isHttpsUrl("javascript:alert(1)"))
        assertFalse(ActionResultNormalizer.isHttpsUrl(" https://appactor.com"))
        assertFalse(ActionResultNormalizer.isHttpsUrl("https:///path"))

        assertTrue(ActionResultNormalizer.isDeepLinkUrl("https://appactor.com/open"))
        assertTrue(ActionResultNormalizer.isDeepLinkUrl("myapp://open/paywall?ref=1"))
        assertFalse(ActionResultNormalizer.isDeepLinkUrl("http://appactor.com/open"))
        assertFalse(ActionResultNormalizer.isDeepLinkUrl("javascript:alert(1)"))
        assertFalse(ActionResultNormalizer.isDeepLinkUrl("data:text/html,hi"))
        assertFalse(ActionResultNormalizer.isDeepLinkUrl("file:///etc/passwd"))
        assertFalse(ActionResultNormalizer.isDeepLinkUrl("intent://scan/#Intent;scheme=zxing;end"))
        assertFalse(ActionResultNormalizer.isDeepLinkUrl("myapp:///"))

        val rejectedHttp = ActionResultNormalizer.dispatchAction(
            buildJsonObject {
                put("type", "openUrl")
                put("url", "http://example.com")
            },
            mapOf("onOpenUrl" to { "completed" }),
        )
        assertFalse(rejectedHttp.handled)
        assertEquals(ActionResultStatus.FAILED, rejectedHttp.status)

        val rejectedJsDeepLink = ActionResultNormalizer.dispatchAction(
            buildJsonObject {
                put("type", "deepLink")
                put("url", "javascript:void(0)")
            },
            mapOf("onDeepLink" to { "completed" }),
        )
        assertFalse(rejectedJsDeepLink.handled)
        assertEquals(ActionResultStatus.FAILED, rejectedJsDeepLink.status)

        val allowedDeepLink = ActionResultNormalizer.dispatchAction(
            buildJsonObject {
                put("type", "deepLink")
                put("url", "myapp://settings")
            },
            mapOf("onDeepLink" to { "completed" }),
        )
        assertTrue(allowedDeepLink.handled)
        assertEquals(ActionResultStatus.COMPLETED, allowedDeepLink.status)

        val denied = ActionResultNormalizer.dispatchAction(
            buildJsonObject {
                put("type", "requestPermission")
                put("permission", "notifications")
            },
            mapOf("onRequestPermission" to { "denied" }),
        )
        assertEquals(ActionResultStatus.DENIED, denied.status)
        assertEquals(false, denied.ok)

        val cancelled = ActionResultNormalizer.dispatchAction(
            buildJsonObject {
                put("type", "requestPermission")
                put("permission", "notifications")
            },
            mapOf("onRequestPermission" to { "cancelled" }),
        )
        assertEquals(ActionResultStatus.CANCELLED, cancelled.status)
        assertEquals(false, cancelled.ok)
    }

    @Test
    fun routeAndLocalizationFixesMatchJsParity() {
        // 1. Whole-destination route selection: matching flow wins over fallback screen.
        val goalCond = RouteCondition.Question(question = "hedef", kind = "choice", test = "equals", value = "formda_kal")
        val target = RouteEvaluator.routeTarget(
            routes = listOf(ResolvedRoute(listOf(goalCond), screen = null, flow = "premium")),
            fallbackScreen = "genel",
            answerOf = { listOf("formda_kal") },
        )
        assertEquals(RouteTarget.Flow("premium"), target)

        // 2. StoreWordForms retains zero/two/few/many on Arabic flows in fixture + 13 plural rules & digits.
        val arabicFlow = fixture["flows"]!!.jsonArray
            .map { it.jsonObject }
            .first { it["language"]!!.jsonPrimitive.content == "ar" }["flow"]!!.jsonObject
        val decodedAr = ResolvedFlowDecoder.decode(arabicFlow.toString())
        assertEquals("{count} يوم", decodedAr.storeWords.day.zero)
        assertEquals("يومان", decodedAr.storeWords.day.two)
        assertEquals("{count} أيام", decodedAr.storeWords.day.few)
        assertEquals("{count} يومًا", decodedAr.storeWords.day.many)
        listOf(0, 1, 2, 3, 11).forEach { count ->
            val formatted = TextTemplateResolver.formatPeriod("day", count, decodedAr.storeWords)
            assertTrue("Arabic day($count) must be non-empty", formatted.isNotEmpty())
        }
        assertEquals("0 يوم", TextTemplateResolver.formatPeriod("day", 0, decodedAr.storeWords))
        assertEquals("يوم", TextTemplateResolver.formatPeriod("day", 1, decodedAr.storeWords))
        assertEquals("يومان", TextTemplateResolver.formatPeriod("day", 2, decodedAr.storeWords))
        assertEquals("3 أيام", TextTemplateResolver.formatPeriod("day", 3, decodedAr.storeWords))
        assertEquals("11 يومًا", TextTemplateResolver.formatPeriod("day", 11, decodedAr.storeWords))

        val ruWords = StoreWords(
            plural = "eastSlavic",
            day = StoreWordForms(bare = "день", one = "{count} день", other = "{count} дней", few = "{count} дня", many = "{count} дней"),
        )
        assertEquals("1 день", TextTemplateResolver.formatPeriod("day", 1, ruWords))
        assertEquals("2 дня", TextTemplateResolver.formatPeriod("day", 2, ruWords))
        assertEquals("5 дней", TextTemplateResolver.formatPeriod("day", 5, ruWords))

        val plWords = StoreWords(
            plural = "polish",
            day = StoreWordForms(bare = "dzień", one = "{count} dzień", other = "{count} dnia", few = "{count} dni", many = "{count} dni"),
        )
        assertEquals("1 dzień", TextTemplateResolver.formatPeriod("day", 1, plWords))
        assertEquals("2 dni", TextTemplateResolver.formatPeriod("day", 2, plWords))
        assertEquals("5 dni", TextTemplateResolver.formatPeriod("day", 5, plWords))

        val bnWords = StoreWords(
            plural = "zeroOne",
            digits = "০১২৩৪৫৬৭৮৯",
            day = StoreWordForms(bare = "দিন", one = "{count} দিন", other = "{count} দিন"),
        )
        assertEquals("৭ দিন", TextTemplateResolver.formatPeriod("day", 7, bnWords))
        assertEquals("many", TextTemplateResolver.pluralCategory("oneMany", 1_000_000))
        assertEquals("one", TextTemplateResolver.pluralCategory("zeroOneMany", 0))
        assertEquals("few", TextTemplateResolver.pluralCategory("czech", 3))
        assertEquals("one", TextTemplateResolver.pluralCategory("croatian", 21))
        assertEquals("two", TextTemplateResolver.pluralCategory("slovenian", 102))
        assertEquals("few", TextTemplateResolver.pluralCategory("romanian", 0))
        assertEquals("two", TextTemplateResolver.pluralCategory("hebrew", 2))
        assertEquals("other", TextTemplateResolver.pluralCategory("other", 1))

        // 3. ActionResultNormalizer unwraps JsonPrimitive and preserves explicit JsonNull permission.
        val failedFromJson = ActionResultNormalizer.dispatchAction(
            buildJsonObject { put("type", "purchase") },
            mapOf("onPurchase" to { JsonObject(mapOf("status" to JsonPrimitive("failed"))) }),
        )
        assertEquals(ActionResultStatus.FAILED, failedFromJson.status)

        val deniedPrim = ActionResultNormalizer.normalizePermissionResult(JsonPrimitive("denied"))
        assertEquals(PermissionResultStatus.DENIED, deniedPrim.status)
        assertFalse(deniedPrim.ok)

        val explicitNullPerm = ActionResultNormalizer.dispatchAction(
            buildJsonObject {
                put("type", "requestPermission")
                put("permission", "notifications")
            },
            mapOf(
                "onRequestPermission" to {
                    JsonObject(mapOf("status" to JsonPrimitive("denied"), "permission" to JsonNull))
                },
            ),
        )
        assertEquals(ActionResultStatus.DENIED, explicitNullPerm.status)
        assertNull((explicitNullPerm.result as NormalizedPermissionResult).permission)

        // 4. URL validator port range, backslash, \uFEFF / Unicode whitespace, and IDN host.
        assertFalse(ActionResultNormalizer.isHttpsUrl("https://example.com:65536/"))
        assertFalse(ActionResultNormalizer.isHttpsUrl("https://example.com/a\uFEFFb"))
        assertFalse(ActionResultNormalizer.isHttpsUrl("https://example.com\uFEFF"))
        assertFalse(ActionResultNormalizer.isHttpsUrl("https://example.com\\a"))
        assertFalse(ActionResultNormalizer.isDeepLinkUrl("myapp://\uFEFF"))
        assertTrue(ActionResultNormalizer.isHttpsUrl("https://bücher.example/"))

        // 5. Field containing only U+0085 (NEL) is treated as unanswered.
        val nelCond = RouteCondition.Question(question = "note", kind = "field", test = "unanswered")
        assertTrue(RouteEvaluator.conditionHolds(nelCond, "\u0085"))
    }

    private fun parseNavState(obj: JsonObject): NavigationState = NavigationState(
        stack = obj["stack"]!!.jsonArray.map { it.jsonPrimitive.content },
        sheet = obj["sheet"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull,
    )

    private fun assertNavState(label: String, expected: JsonObject, actual: NavigationState) {
        val expectedStack = expected["stack"]!!.jsonArray.map { it.jsonPrimitive.content }
        val expectedSheet = expected["sheet"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
        assertEquals("stack for $label", expectedStack, actual.stack)
        assertEquals("sheet for $label", expectedSheet, actual.sheet)
    }

    private fun assertSequenceSample(label: String, expected: JsonObject, actual: SequenceSample) {
        assertEquals("elapsedMs for $label", expected["elapsedMs"]!!.jsonPrimitive.double, actual.elapsedMs, 1e-6)
        assertEquals("sampleMs for $label", expected["sampleMs"]!!.jsonPrimitive.double, actual.sampleMs, 1e-6)
        assertEquals("phaseIndex for $label", expected["phaseIndex"]!!.jsonPrimitive.double.toInt(), actual.phaseIndex)
        assertEquals("phaseName for $label", expected["phaseName"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull, actual.phaseName)

        val expectedParts = expected["parts"]!!.jsonArray
        assertEquals("parts count for $label", expectedParts.size, actual.parts.size)
        for (i in expectedParts.indices) {
            assertPartMap("$label part[$i]", expectedParts[i].jsonObject, actual.parts[i])
        }

        val expectedByName = expected["byName"]!!.jsonObject
        assertEquals("byName keys for $label", expectedByName.keys, actual.byName.keys)
        for ((partName, partObj) in expectedByName) {
            assertPartMap("$label byName[$partName]", partObj.jsonObject, actual.byName[partName]!!)
        }
    }

    private fun assertPartMap(label: String, expected: JsonObject, actual: Map<String, SequenceSampleValue>) {
        assertEquals("keys for $label", expected.keys, actual.keys)
        for ((prop, elem) in expected) {
            val actualVal = actual[prop]
            when (elem) {
                is JsonNull -> assertEquals("$label.$prop", SequenceSampleValue.Null, actualVal)
                is JsonPrimitive -> {
                    if (elem.isString) {
                        assertEquals("$label.$prop", elem.content, (actualVal as? SequenceSampleValue.Text)?.value)
                    } else {
                        val expectedNum = elem.double
                        val actualNum = (actualVal as? SequenceSampleValue.Number)?.value
                            ?: fail("$label.$prop expected number $expectedNum, got $actualVal")
                        if (abs(expectedNum - actualNum as Double) > 1e-6) {
                            fail("$label.$prop expected $expectedNum, got $actualNum")
                        }
                    }
                }
                else -> fail("$label.$prop unexpected expected element: $elem")
            }
        }
    }
}
