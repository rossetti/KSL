package ksl.modeling.decision

import ksl.modeling.variable.TWResponse
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 *  What actually decides the order when two elements' epochs coincide.
 *
 *  Two elements that both take the default `myEpochPriority` have *equal* priorities, so priority
 *  decides nothing between them and something else must. This class finds out what, by measurement.
 *
 *  `KSLEvent.compareTo` breaks a time-and-priority tie on event **id**: a lower id was created
 *  earlier. A deferred decision posts a zero-delay event when it is requested, so at equal
 *  priorities the order is the order in which the decisions were requested. Neither the order in
 *  which the owning model elements were constructed nor the order of the `decisionElement { }`
 *  declarations shows through.
 *
 *  That order is deterministic and reproducible, but it is **not declared**. The default priority
 *  is left alone (an automatically distinct default per element would hide the tie rather than
 *  resolve it, and would take away the ability to express a genuine tie), and the remedy is
 *  asserted here instead: an explicit `myEpochPriority` beats the tie-break in both directions, so
 *  a model that needs an order can state one.
 *
 *  A coincidence carries no game-theoretic meaning. The question here is narrower and purely
 *  mechanical: what runs first, and on account of what.
 */
class CoincidentEpochOrderingTest {

    /**
     *  One decision element that records its own name the instant its rule is called, into a list
     *  shared with its siblings. The list is the order of decisions at each coincident instant.
     */
    private class Unit(
        parent: ModelElement,
        name: String,
        private val trace: MutableList<String>
    ) : ModelElement(parent, name) {

        val level = TWResponse(this, name = "${this.name}:Level", initialValue = 1.0)
        var setting: Double = 0.0

        /** Asks for a decision at the current instant, through the deferred entry point. */
        fun review() = review.requestDecision("review")

        lateinit var review: DecisionElement

        fun declare(priority: Int? = null) {
            val me = this.name
            review = decisionElement("${this.name}:Review") {
                observe(level)
                lever(this@Unit, 0.0..10.0, neutral = Neutral.Current { setting },
                    alias = "L") { v -> setting = v }
                if (priority != null) myEpochPriority = priority
                policy = PolicyIfc { _, _ -> trace += me; doubleArrayOf(1.0) }
            }
        }
    }

    /**
     *  Asks both units for a decision at each coincident instant.
     *
     *  Through `requestDecision`, deliberately: since the element does not own its timing, the
     *  ordering that matters is that of two *deferred* epochs at one instant. Both post a
     *  zero-delay event, and the executive orders those by `myEpochPriority` and then by event id.
     *  An immediate `decide` would order by nothing but the order the caller happened to write,
     *  which is the caller's own business and not a property of this subsystem.
     */
    private class Coincide(
        parent: ModelElement,
        private val first: Unit,
        private val second: Unit,
        private val times: List<Double>
    ) : ModelElement(parent, "Coincide") {
        private inner class Fire : EventAction<Nothing>() {
            override fun action(event: KSLEvent<Nothing>) {
                first.review(); second.review()
            }
        }
        override fun initialize() { for (t in times) Fire().schedule(t) }
    }

    /**
     *  Builds a two-element model, runs it over two coincident epochs, and returns the order in
     *  which the two elements decided.
     *
     *  The two orderings are separate knobs on purpose: the tests show that neither of them decides
     *  the order at equal priorities.
     *
     *  @param constructAFirst construct subsystem A before B, or B before A
     *  @param declareAFirst call A's `decisionElement { }` before B's, or the reverse
     *  @param aPriority explicit epoch priority for A, or `null` to take the default
     *  @param bPriority explicit epoch priority for B, or `null` to take the default
     */
    private fun order(
        constructAFirst: Boolean,
        declareAFirst: Boolean = constructAFirst,
        aPriority: Int? = null,
        bPriority: Int? = null
    ): List<String> {
        val model = Model("Coincident")
        val trace = mutableListOf<String>()
        val a: Unit
        val b: Unit
        if (constructAFirst) { a = Unit(model, "A", trace); b = Unit(model, "B", trace) }
        else { b = Unit(model, "B", trace); a = Unit(model, "A", trace) }
        if (declareAFirst) { a.declare(aPriority); b.declare(bPriority) }
        else { b.declare(bPriority); a.declare(aPriority) }
        // The requests are made in a fixed order every time, so anything that varies below varies
        // for a reason other than the order they were asked in.
        Coincide(model, a, b, listOf(10.0, 20.0))
        model.numberOfReplications = 1
        model.lengthOfReplication = 25.0          // epochs at 10 and 20, both coincident
        model.simulate()
        return trace.toList()
    }

    /** Both epochs coincide, so the trace must be the same pair twice; returns that pair. */
    private fun pair(trace: List<String>): List<String> {
        assertEquals(4, trace.size, "two elements deciding at t=10 and t=20 is four rule calls")
        assertEquals(trace.subList(0, 2), trace.subList(2, 4),
            "the order at the second coincident epoch differed from the first, so it is not even " +
                "stable within a run — nothing below would mean anything")
        return trace.subList(0, 2)
    }

    /**
     *  Coincident ordering at equal priorities, when the element does not own its timing.
     *
     *  Both elements are asked in an order the caller writes down, so at equal priorities the order
     *  is the order they were asked in, whichever way the subsystems were built or declared. The
     *  construction order of the owning subsystems, which no site that cares about the order can
     *  see, must not show through.
     */
    @Test
    fun atEqualPrioritiesTheOrderFollowsTheOrderTheDecisionsWereRequested() {
        println()
        val builtABDeclaredAB = pair(order(constructAFirst = true, declareAFirst = true))
        val builtABDeclaredBA = pair(order(constructAFirst = true, declareAFirst = false))
        val builtBADeclaredAB = pair(order(constructAFirst = false, declareAFirst = true))
        val builtBADeclaredBA = pair(order(constructAFirst = false, declareAFirst = false))

        println("Coincident epochs: default priorities on both elements, both asked A then B")
        println("    built A,B declared A,B -> ${builtABDeclaredAB.joinToString(", ")}")
        println("    built A,B declared B,A -> ${builtABDeclaredBA.joinToString(", ")}")
        println("    built B,A declared A,B -> ${builtBADeclaredAB.joinToString(", ")}")
        println("    built B,A declared B,A -> ${builtBADeclaredBA.joinToString(", ")}")

        // A is asked first in every arm, so A decides first in every arm -- and neither the
        // construction order nor the declaration order shows through any more.
        for (arm in listOf(builtABDeclaredAB, builtABDeclaredBA, builtBADeclaredAB, builtBADeclaredBA)) {
            assertEquals(listOf("A", "B"), arm,
                "at equal priorities the order must follow the order the decisions were requested; " +
                    "if construction order still showed through, the order would depend on something " +
                    "no declaration site can see")
        }
    }

    /**
     *  The remedy, measured. An element that must act first can say so, and what it says beats the
     *  tie-break in **both** directions, which is what makes stating a priority, rather than
     *  changing the default, the right response to an undeclared tie.
     */
    @Test
    fun anExplicitEpochPriorityDecidesTheOrderWhicheverWayTheElementsAreBuilt() {
        println()
        // MEDIUM_PRIORITY (10 000) sorts ahead of the default MEDIUM_LOW_PRIORITY (100 000):
        // KSLEvent.compareTo takes the smaller priority first.
        val ahead = KSLEvent.MEDIUM_PRIORITY

        val bAheadBuiltAB = pair(order(constructAFirst = true, bPriority = ahead))
        val bAheadBuiltBA = pair(order(constructAFirst = false, bPriority = ahead))
        val aAheadBuiltAB = pair(order(constructAFirst = true, aPriority = ahead))
        val aAheadBuiltBA = pair(order(constructAFirst = false, aPriority = ahead))

        println("Coincident epochs: one element given epochPriority = MEDIUM_PRIORITY")
        println("    B ahead, built A,B → ${bAheadBuiltAB.joinToString(", ")}")
        println("    B ahead, built B,A → ${bAheadBuiltBA.joinToString(", ")}")
        println("    A ahead, built A,B → ${aAheadBuiltAB.joinToString(", ")}")
        println("    A ahead, built B,A → ${aAheadBuiltBA.joinToString(", ")}")

        assertEquals(listOf("B", "A"), bAheadBuiltAB,
            "B was constructed second and given the earlier priority; priority must win")
        assertEquals(listOf("B", "A"), bAheadBuiltBA)
        assertEquals(listOf("A", "B"), aAheadBuiltBA,
            "A was constructed second and given the earlier priority; priority must win here too, " +
                "or the remedy only works when it agrees with the construction order and is no remedy")
        assertEquals(listOf("A", "B"), aAheadBuiltAB)
    }

    /**
     *  The priority an element will actually use is readable before the run, so a model that cares
     *  about coincident order can check it rather than infer it from a trace.
     */
    @Test
    fun theEpochPriorityAnElementWillUseIsVisibleFromOutside() {
        val model = Model("Visible")
        val trace = mutableListOf<String>()
        val a = Unit(model, "A", trace)
        val b = Unit(model, "B", trace)
        a.declare()
        b.declare(KSLEvent.MEDIUM_PRIORITY)

        val ea = model.getModelElement("A:Review") as DecisionElement
        val eb = model.getModelElement("B:Review") as DecisionElement
        println()
        println("declared epoch priorities: A=${ea.declaredEpochPriority} B=${eb.declaredEpochPriority}")

        assertEquals(KSLEvent.MEDIUM_LOW_PRIORITY, ea.declaredEpochPriority,
            "the default is documented as MEDIUM_LOW_PRIORITY; a modeler comparing two elements " +
                "needs the default to be a stated number rather than one they must discover")
        assertEquals(KSLEvent.MEDIUM_PRIORITY, eb.declaredEpochPriority)
        assertTrue(eb.declaredEpochPriority < ea.declaredEpochPriority,
            "and lower sorts earlier, so the comparison a modeler would make is the right one")
    }
}
