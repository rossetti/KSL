package ksl.modeling.decision

import ksl.controls.ControlType
import ksl.controls.KSLControl
import ksl.modeling.decision.descriptor.*
import ksl.modeling.variable.CounterCIfc
import ksl.modeling.variable.Response
import ksl.modeling.variable.ResponseCIfc
import ksl.modeling.variable.ResponseIfc
import ksl.simulation.KSLEvent
import ksl.simulation.ModelElement
import ksl.utilities.GetValueIfc
import java.util.concurrent.CopyOnWriteArrayList

/**
 *  The identity of a declared lever. A lever is (target, limits, domain, write), so its
 *  identity is its own — not that of the element it writes, which may back several levers.
 *  Pure data: holding one confers no access to anything.
 *
 *  **It names its element as well as itself, and that is not decoration.** A ref from one
 *  element must not narrow another, and a bare declared name cannot enforce that: two elements
 *  declaring the same alias (which is exactly what two instances of one subsystem produce)
 *  would let one element's reference silently narrow the other's lever, and the call would do
 *  something other than what it appeared to say.
 *
 *  Identity is by *name* rather than by object, because names come from the model and the
 *  descriptor is keyed on them — and element names are unique within a model
 *  (`Model.addToModelElementMap`), so the pair is a key. Across two models it deliberately is
 *  not: a ref reads "lever `staff` of element `Review`", which is what a late binding against a
 *  freshly built model would want to resolve.
 */
@ConsistentCopyVisibility
data class LeverRef internal constructor(val elementName: String, val declaredName: String)

/**
 *  The identity of a declared reward term. A term is (source, kind, rate, sense), so its
 *  identity is its own — one source may back several terms at different rates or senses.
 *
 *  Carries its element for the same reason [LeverRef] does: levers and rewards are declared
 *  alike, and a defect fixed on one side alone tends to recur on the other.
 */
@ConsistentCopyVisibility
data class RewardRef internal constructor(val elementName: String, val declaredName: String)

/**
 *  A declared observation: a name and something to read it from.
 */
internal class ObservationDecl(
    val name: String,
    val source: GetValueIfc,
    /**
     *  What this reading is measured in — "jobs", "server-units", "$/hour". Optional, and
     *  optional deliberately: requiring it would be ceremony on every
     *  declaration, and the library cannot verify it against anything. What it can do is
     *  carry it where a rule and an error message can reach it.
     */
    val unit: String? = null
)

/**
 *  A declared lever.
 *
 *  [read] is non-null exactly when [kind] is [LeverKind.SETTING], and it is not a separate
 *  optional argument: it is the content of `Neutral.Current`. KSL has no uniform settable
 *  interface, so the block form of the DSL can always supply a write and cannot always supply a
 *  read; tying the reader to the neutral keeps "no reader" from meaning two different things.
 *
 *  [neutralValue] is what this lever does when a rule declines to act on it. For a setting it
 *  reads the current value; for a transaction it returns the declared constant.
 */
internal class LeverDecl(
    val name: String,
    val owner: ModelElement,
    val domain: LeverDomain,
    val kind: LeverKind,
    val modelLowerLimit: Double,
    val modelUpperLimit: Double,
    val levels: List<String>?,
    val write: (Double) -> Unit,
    val read: (() -> Double)?,
    val neutralValue: () -> Double,
    /** 𝒳(s) for this lever, evaluated at every epoch. Null means "the envelope is the set". */
    val boundsFn: (() -> ClosedFloatingPointRange<Double>)? = null,
    /** What this lever is measured in. Optional; see [ObservationDecl.unit]. */
    val unit: String? = null
) {
    var lowerBound: Double = modelLowerLimit
    var upperBound: Double = modelUpperLimit

    val stateDependent: Boolean get() = boundsFn != null

    /**
     *  Envelope ∩ narrowed ∩ 𝒳(s). The first two are [modelLowerLimit]..[modelUpperLimit]
     *  and [lowerBound]..[upperBound]; the third comes from [boundsFn] if declared.
     */
    fun feasibleRange(): ClosedFloatingPointRange<Double> {
        val f = boundsFn ?: return lowerBound..upperBound
        val x = f()
        // INTERSECTION, not containment. "What this region is owed" may legitimately exceed
        // "what one truck holds"; the effective set is simply the smaller of the two, and an
        // empty intersection is the empty-set case, where the lever takes its declared neutral,
        // rather than an error. Requiring 𝒳(s) to lie inside the envelope would reject natural
        // declarations.
        return maxOf(lowerBound, x.start)..minOf(upperBound, x.endInclusive)
    }

    fun info(): LeverInfo = LeverInfo(
        name = name,
        domain = domain,
        kind = kind,
        modelLowerLimit = modelLowerLimit,
        modelUpperLimit = modelUpperLimit,
        supportsCurrentValue = read != null,
        levels = levels,
        unit = unit
    )
}

/**
 *  Declared through [decisionElement]; never constructed directly.
 */
class DecisionElement internal constructor(
    parent: ModelElement,
    name: String
) : ModelElement(parent, name) {

    // ---- Declared structure, fixed at construction ------------------------------
    internal val myObservationDecls = mutableListOf<ObservationDecl>()
    internal val myLeverDecls = mutableListOf<LeverDecl>()
    internal val myJointConstraints = mutableListOf<JointConstraint>()

    /**
     *  The joint constraints as the element evaluates them. [totalFn] is re-read at every
     *  epoch, so a budget may itself be a state. [myJointConstraints] keeps the
     *  declared, serializable form for the descriptor.
     */
    internal class JointDecl(
        val equality: Boolean,
        val names: List<String>,
        val totalFn: () -> Double,
        val stateDependent: Boolean
    ) {
        /**
         *  How the constraint reads back to whoever declared it. Used in the rejection
         *  message when two constraints claim one lever, so the modeler sees both.
         *  A state-dependent total is not evaluated here — at construction there is no
         *  state to evaluate it against.
         */
        fun describe(): String {
            val rel = if (equality) "==" else "<="
            val rhs = if (stateDependent) "a state-dependent total" else totalFn().toString()
            return "sum(${names.joinToString(", ")}) $rel $rhs"
        }
    }
    internal val myJointDecls = mutableListOf<JointDecl>()

    /**
     *  A model-authored atomic multi-lever write.
     *
     *  The element's ordering rule (decreases before increases) keeps the common case feasible at
     *  every intermediate point, and that is *not* atomicity: between two writes a joint constraint
     *  can be momentarily violated, and a model that observes itself mid-action can see it. Where
     *  that matters, the model author supplies one function that moves the whole group, and the
     *  element calls it once instead of writing the members individually.
     *
     *  [names] is the group in **declaration order**, which is the order [applyAll] receives its
     *  values in — positional, like everything else that crosses this boundary.
     */
    internal class BatchDecl(val names: List<String>, val applyAll: (DoubleArray) -> Unit)

    internal val myBatchDecls = mutableListOf<BatchDecl>()
    internal val myRewardDecls = mutableListOf<RewardDecl>()

    /**
     *  Constraints where some but not all levers declared a unit, so `build()`'s consistency
     *  check saw only part of the sum. Reported by [unitCoverage] rather than rejected: a
     *  partial declaration is a legitimate half-step, and refusing it would make `unit`
     *  all-or-nothing, which would be ceremony.
     */
    internal val myPartiallyUnitedConstraints = mutableListOf<Int>()

    /**
     *  What the declaration says about units, and what it therefore could not check.
     *
     *  A field that documents an invariant nothing enforces is a fault, and the
     *  honest answer to "is `unit` load-bearing?" is *partly* — it is checked where units
     *  combine, printed where a value is reported, and available to a rule that wants to
     *  require one. This makes the remaining gap countable instead of rhetorical.
     */
    fun unitCoverage(): UnitCoverage = UnitCoverage(
        observationsDeclared = myObservationDecls.count { it.unit != null },
        observations = myObservationDecls.size,
        leversDeclared = myLeverDecls.count { it.unit != null },
        levers = myLeverDecls.size,
        constraintsChecked = myJointDecls.indices.count { k ->
            k !in myPartiallyUnitedConstraints &&
                myJointDecls[k].names.all { n -> myLeverDecls.first { it.name == n }.unit != null }
        },
        constraintsPartlyChecked = myPartiallyUnitedConstraints.size,
        constraints = myJointDecls.size
    )

    lateinit var catalog: DecisionCatalog
        internal set

    internal fun buildCatalog() {
        catalog = DecisionCatalog(
            owner = this,
            observations = myObservationDecls.associate { it.name to it.source },
            actuators = myLeverDecls.associate { d -> d.name to declToActuator(d) },
            leverInfos = myLeverDecls.associate { it.name to it.info() },
            rewardSources = emptyMap(),
            observationNames = myObservationDecls.map { it.name },
            leverNames = myLeverDecls.map { it.name }
        )
    }

    private fun declToActuator(decl: LeverDecl): LeverActuator {
        val r = decl.read
        return if (r == null) {
            object : LeverActuator {
                override val domain: LeverDomain get() = decl.domain
                override val lowerBound: Double get() = decl.lowerBound
                override val upperBound: Double get() = decl.upperBound
                override fun apply(value: Double) = decl.write(value)
            }
        } else {
            object : StatefulLeverActuator {
                override val domain: LeverDomain get() = decl.domain
                override val lowerBound: Double get() = decl.lowerBound
                override val upperBound: Double get() = decl.upperBound
                override fun apply(value: Double) = decl.write(value)
                override fun currentValue(): Double = r()
            }
        }
    }

    fun descriptor(): DecisionSurfaceDescriptor = DecisionSurfaceDescriptor(
        name = this.name,
        observations = myObservationDecls.map { ObservationDescriptor(it.name, unit = it.unit) },
        levers = myLeverDecls.map {
            LeverDescriptor(
                name = it.name,
                domain = it.domain,
                modelLowerLimit = it.modelLowerLimit,
                modelUpperLimit = it.modelUpperLimit,
                lowerBound = it.lowerBound,
                upperBound = it.upperBound,
                kind = it.kind,
                stateDependent = it.stateDependent,
                levels = it.levels,
                unit = it.unit
            )
        },
        constraints = myJointConstraints.toList(),
        rewards = myRewardDecls.map {
            RewardDescriptor(it.name, it.sourceRef, it.kind, it.declaredRate, it.sense)
        },
        episode = EpisodeDescriptor(maxEpochs = myMaxEpochs, hasTerminalCondition = myTerminalCondition != null),
        feasibility = myFeasibilityPolicy
    )

    // ---- Parameterization: replication-initial -------------------------
    private var myPolicy: PolicyIfc = NeutralPolicy

    /**
     *  The rule. Replication-initial: the setter throws while the model is running.
     *  Assigning a [ShapeAwarePolicyIfc] calls its configure(descriptor()) immediately,
     *  so a rule that requires something of the shape, or must build something from it,
     *  fails or does its work here rather than at the first epoch.
     */
    var policy: PolicyIfc
        get() = myPolicy
        set(value) {
            requireNotRunning("policy")

            // EVERYTHING THAT CAN FAIL HAPPENS FIRST, and the irreversible act happens last.
            // `configure` rejects a policy whose shape does not match the declaration (FixedPolicy
            // checks its arity there), so it runs before the incumbent is closed and replaced.
            // Otherwise a refused assignment would leave the element holding the rule that had just
            // refused it, with the previous rule closed and unrecoverable, behind an exception that
            // reads as "nothing happened".
            if (value is ShapeAwarePolicyIfc) value.configure(descriptor())

            // Replacement is the one moment the element is definitively finished with a
            // policy it was handed, so it is the one moment it closes one. A comparison of k
            // policies assigns k rules to one element in a loop, and leaving each of the k-1
            // superseded rules unclosed would leak whatever they hold.
            //
            // Assigning the SAME policy back is not a replacement and must not close it — that
            // reads as a no-op at the call site and would otherwise release a live resource.
            val superseded = if (value !== myPolicy) myPolicy as? ManagedPolicyIfc else null

            // COMMIT BEFORE CLOSING. `close` is irreversible AND fallible. With the commit after it,
            // a close that threw would leave the element holding an incumbent it had already
            // closed, and every retry would re-close and re-throw: the element would be permanently
            // wedged and the replacement could never happen.
            //
            // The replacement is the primary act; closing the superseded policy is a courtesy
            // performed on the caller's behalf. If the courtesy fails the primary act still
            // stands and the failure is reported — which is how afterExperiment() already treats
            // the same pair of obligations.
            myPolicy = value
            superseded?.close()
        }
    internal var myEpochPriority: Int = KSLEvent.MEDIUM_LOW_PRIORITY

    /**
     *  Which of the two events at a coinciding instant runs first.
     *
     *  The ordering is a CONSEQUENCE of `myEpochPriority` sorting ahead of this element's
     *  `warmUpPriority`, not a fact about the design. Since both are settable, an intended
     *  ordering could be inverted by declaring a number and nothing would say so. Declaring the
     *  intent lets `build()` check the numbers against it.
     */
    internal var myWarmUpOrdering: WarmUpOrdering = WarmUpOrdering.EPOCH_FIRST
    internal var myTerminalCondition: (() -> Boolean)? = null

    private var myFeasibilityPolicy: FeasibilityPolicy = FeasibilityPolicy.REJECT
    var feasibilityPolicy: FeasibilityPolicy
        get() = myFeasibilityPolicy
        set(value) { requireNotRunning("feasibilityPolicy"); myFeasibilityPolicy = value }

    internal var myMaxEpochs: Int = Int.MAX_VALUE

    /**
     *  A cap on decisions per episode.
     *
     *  A `@KSLControl`, so `simopt` can search it through the path it already uses, with its bound
     *  set to the setter's exact domain: `lowerBound = 1.0` is the exact domain of a setter that
     *  requires `> 0`, so the clamp can only ever deliver a value the setter accepts.
     *
     *  It matters because the caller decides how often a decision is taken, so a runaway caller is
     *  bounded by nothing else.
     */
    @set:KSLControl(controlType = ControlType.INTEGER, lowerBound = 1.0)
    var maxEpochs: Int
        get() = myMaxEpochs
        set(value) {
            requireNotRunning("maxEpochs")
            require(value > 0) { "maxEpochs must be > 0, but $value was assigned." }
            myMaxEpochs = value
        }

    /**
     *  Resolve the lever declared over [owner]. The owner is a lookup KEY here, not the
     *  lever's identity: it must resolve to exactly one lever, and throws
     *  AmbiguousLeverException if it backs several.
     */
    fun leverFor(owner: ModelElement): LeverRef {
        val hits = myLeverDecls.filter { it.owner === owner }
        if (hits.isEmpty()) {
            throw BindingException(owner.name, myLeverDecls.map { it.name })
        }
        if (hits.size > 1) {
            throw AmbiguousLeverException(owner.name, hits.map { it.name })
        }
        return LeverRef(this.name, hits.single().name)
    }

    /** Resolve a declared lever by name. */
    fun leverRef(declaredName: String): LeverRef {
        myLeverDecls.firstOrNull { it.name == declaredName }
            ?: throw BindingException(declaredName, myLeverDecls.map { it.name })
        return LeverRef(this.name, declaredName)
    }

    /**
     *  Resolve a ref against *this* element, refusing one that belongs to another.
     *
     *  The element check comes first and is separate from the name check, because the two are
     *  different mistakes with different repairs: a name this element does not declare is a typo
     *  or a stale alias, and a ref from a sibling element is a call that would otherwise have
     *  narrowed the wrong lever without saying so.
     */
    private fun declOf(lever: LeverRef): LeverDecl {
        if (lever.elementName != this.name) {
            throw BindingException(
                "${lever.elementName}:${lever.declaredName}",
                myLeverDecls.map { "${this.name}:${it.name}" },
                "That reference was issued by decision element '${lever.elementName}' and this is " +
                    "'${this.name}'. Ask this element for its own: leverRef(\"${lever.declaredName}\") " +
                    "or leverFor(target)."
            )
        }
        return myLeverDecls.firstOrNull { it.name == lever.declaredName }
            ?: throw BindingException(lever.declaredName, myLeverDecls.map { it.name })
    }

    fun narrow(lever: LeverRef, limits: IntRange) {
        requireNotRunning("narrow")
        narrow(lever, limits.first.toDouble()..limits.last.toDouble())
    }

    fun narrow(lever: LeverRef, limits: ClosedFloatingPointRange<Double>) {
        requireNotRunning("narrow")
        val d = declOf(lever)
        // Non-integral limits on an INTEGER domain. The declaration path cannot
        // produce them — `lever(owner, IntRange)` takes integers — but this overload can, and the
        // consequence is two accessors of one lever disagreeing: `limitsOf` truncates 1.5 to 1
        // while `prepare` computes feasibility against 1.5 and rejects an action of 1. That is the
        // same disagreement the element prevents between `contains` and `prepare`.
        //
        // Rejected rather than rounded inward: rounding is clamping's cousin,
        // and a narrowing that quietly becomes a different narrowing is the thing this call refuses
        // to do.
        if (d.domain == LeverDomain.INTEGER &&
            (limits.start != Math.rint(limits.start) || limits.endInclusive != Math.rint(limits.endInclusive))
        ) {
            throw NarrowingException(
                "Cannot narrow '${d.name}' to [${limits.start}, ${limits.endInclusive}]: the lever's " +
                    "domain is INTEGER and those bounds are not integral. `limitsOf` would report " +
                    "[${limits.start.toInt()}, ${limits.endInclusive.toInt()}] while the element " +
                    "accepted a different set, so the two would disagree. Narrow with an " +
                    "IntRange, or state integral bounds."
            )
        }
        if (limits.start < d.modelLowerLimit || limits.endInclusive > d.modelUpperLimit) {
            throw NarrowingException(
                "Cannot narrow '${d.name}' to [${limits.start}, ${limits.endInclusive}]: the model " +
                    "declares [${d.modelLowerLimit}, ${d.modelUpperLimit}]. Narrowing may only shrink."
            )
        }
        d.lowerBound = limits.start
        d.upperBound = limits.endInclusive
    }

    fun limitsOf(lever: LeverRef): IntRange {
        val d = declOf(lever)
        return d.lowerBound.toInt()..d.upperBound.toInt()
    }

    fun boundsOf(lever: LeverRef): ClosedFloatingPointRange<Double> {
        val d = declOf(lever)
        return d.lowerBound..d.upperBound
    }

    /**
     *  Resolve the reward term declared over [source]. Symmetric with [leverFor], including its
     *  failure modes: a source backing several terms is ambiguous.
     */
    fun rewardFor(source: ResponseCIfc): RewardRef {
        val hits = myRewardDecls.filter { it.source.name == source.name }
        if (hits.isEmpty()) throw BindingException(source.name, myRewardDecls.map { it.name })
        if (hits.size > 1) throw AmbiguousLeverException(source.name, hits.map { it.name })
        return RewardRef(this.name, hits.single().name)
    }

    fun rewardRef(declaredName: String): RewardRef {
        myRewardDecls.firstOrNull { it.name == declaredName }
            ?: throw BindingException(declaredName, myRewardDecls.map { it.name })
        return RewardRef(this.name, declaredName)
    }

    /**
     *  A rate is a parameter, so it is replication-initial and re-signed on assignment —
     *  the sense was fixed at declaration and only the magnitude is being set here.
     */
    fun rewardRate(term: RewardRef, rate: Double) {
        requireNotRunning("rewardRate")
        if (term.elementName != this.name) {
            throw BindingException(
                "${term.elementName}:${term.declaredName}",
                myRewardDecls.map { "${this.name}:${it.name}" },
                "That reference was issued by decision element '${term.elementName}' and this is " +
                    "'${this.name}'. Ask this element for its own: rewardRef(\"${term.declaredName}\")."
            )
        }
        val i = myRewardDecls.indexOfFirst { it.name == term.declaredName }
        if (i < 0) throw BindingException(term.declaredName, myRewardDecls.map { it.name })
        val d = myRewardDecls[i]
        myRewardDecls[i] = RewardDecl(
            name = d.name, kind = d.kind,
            signedRate = if (d.sense == RewardSense.COST) -rate else rate,
            declaredRate = rate, sense = d.sense, source = d.source, sourceRef = d.sourceRef
        )
    }

    private var myPolicyLabel: String? = null
    /** Labels this rule in trajectories and reports. Defaults to the policy's class name. */
    var policyLabel: String
        get() = myPolicyLabel ?: (myPolicy::class.simpleName ?: "policy")
        set(value) { requireNotRunning("policyLabel"); myPolicyLabel = value }

    // ---- Observation ------------------------------------------------------------
    /**
     *  `"<name>:TotalReward"`, an **ordinary `Response`** so that
     *  `ReplicationDataCollector` and `model.print()` find it with no special case.
     *
     *  One observation per replication, published where the episode ends — at the epoch that ends
     *  it if it ends early, otherwise at `replicationEnded()`.
     *
     *  **It exists only when a reward is declared.** A decision element under `NeutralPolicy` must
     *  reproduce the unmodified model, and a response created eagerly would give the arm carrying
     *  the element one response the other did not. The report's shape follows the declaration,
     *  because declaring a reward is asking for a number, and an element that declares none must
     *  remain invisible.
     */
    private var myEstimand: Response? = null

    val estimand: ResponseCIfc
        get() = myEstimand ?: throw IllegalStateException(
            "'${this.name}' declares no reward, so there is nothing for its estimand to report. " +
                "Declare one with reward(source, rate). The response is created only when a " +
                "reward is, so that an element without one leaves the model's output unchanged."
        )

    internal fun createEstimand() {
        if (myRewardDecls.isNotEmpty() && myEstimand == null) {
            myEstimand = Response(this, name = "${this.name}:TotalReward")
        }
    }

    /** Reward accrued this replication since the warm-up, in reward units (COST already negated). */
    private var myAccruedReward: Double = 0.0
    private var myEstimandPublished: Boolean = false

    private var myEpochCount: Int = 0
    val epochCount: Int get() = myEpochCount

    private var myLastTermination: TerminationSource? = null
    val lastTermination: TerminationSource? get() = myLastTermination

    /**
     *  The priority this element's epoch events carry. Lower sorts earlier.
     *
     *  Two elements whose epochs coincide and whose priorities **differ** run in priority order,
     *  which is the whole point of being able to set this.
     *
     *  Two whose priorities are **equal** — which is what happens when both take the default —
     *  are separated by [KSLEvent]'s tie-break on event id, so the one whose first epoch was
     *  scheduled earlier goes first. First epochs are scheduled in `initialize`, which runs over
     *  the model-element tree, so in practice the order follows **the order in which the elements'
     *  owning model elements were constructed**. It does *not* follow the order of the
     *  `decisionElement { }` declarations: `CoincidentEpochOrderingTest` shows that reversing two
     *  declarations under unchanged construction order changes nothing.
     *
     *  Either way it is deterministic and reproducible, and either way it is **not declared**, so
     *  it is not a contract to rely on for correctness. An element that must act before another
     *  should say so by setting this to a smaller value than the other's, which beats the tie-break
     *  regardless of construction order.
     */
    val declaredEpochPriority: Int get() = myEpochPriority

    private fun requireNotRunning(what: String) {
        check(model.isNotRunning) {
            "Attempted to set '$what' on ${this.name} while the simulation was running. " +
                "Decision parameters are replication-initial."
        }
    }

    private fun requireRunning(what: String) {
        check(model.hasReplicationStarted) {
            "Attempted to call '$what' on ${this.name} before the replication's first event or outside a run " +
                "(Model.hasReplicationStarted is the check). A decision is taken during a replication, from a caller that is inside an event " +
                "action; there is no state to decide against outside one."
        }
    }

    // ---- Runtime ----------------------------------------------------------------
    internal lateinit var binding: DefaultActionBinding
    private lateinit var ctx: MutableDecisionContext
    private var myLastEpochTime: Double = 0.0
    internal lateinit var rewards: RewardBinding
        private set

    /** What the decision at the previous epoch started, waiting for its successor state. */
    private class Pending(
        val state: DoubleArray,
        /** What was written to the levers, not what the rule asked for. */
        val action: DoubleArray,
        /** What the rule asked for, kept only when it differs from [action]. */
        val proposedAction: DoubleArray?,
        /** Which levers had an empty feasible set at the decision. */
        val unavailable: BooleanArray?,
        val time: Double,
        val epochIndex: Int,
        /** The label the caller gave the decision that opened this interval. */
        val reason: String,
        /** Where that decision's state was read. */
        val provenance: EpochProvenance
    )
    private var myPending: Pending? = null

    // ---- Capture attachment --------------------------------------------
    /**
     *  The attached sinks, in attachment order.
     *
     *  A `CopyOnWriteArrayList` for the reason `ksl.utilities.observers.Emitter` uses one: a sink
     *  that detaches itself, or a `DecisionCapture` closed from another thread, must not corrupt
     *  an iteration in progress. Writes are rare (attachment happens between runs) and reads are
     *  per emitted transition, which is the shape this list is for.
     */
    private val mySinks = CopyOnWriteArrayList<TransitionSink>()

    /**
     *  Whether anything is listening.
     *
     *  Named and used the way `ksl.animation.AnimationSink.isActive` and
     *  `ksl.utilities.observers.Emitter.isObserved` are: the emission site checks this *before*
     *  building the record, so with no sink attached a transition costs one `isEmpty` and no
     *  allocation, rather than two array copies handed to an empty method.
     */
    val isCaptured: Boolean
        get() = mySinks.isNotEmpty()

    /** How many sinks are attached. */
    val countTransitionSinks: Int
        get() = mySinks.size

    /** Whether [sink] is currently attached to this element. */
    fun isTransitionSinkAttached(sink: TransitionSink): Boolean = mySinks.contains(sink)

    /**
     *  Send this element's transitions to [sink], from now until it is detached.
     *
     *  Attachment is external and repeatable, which is what lets a sink be added from `main()` or
     *  from a tool layer rather than written into the element's declaration — the same freedom
     *  `ModelElement.attachModelElementObserver` gives an observer and
     *  `ksl.animation.AnimationCapture` gives an animation trace. Several sinks may be attached;
     *  each receives every record, in attachment order.
     *
     *  **The prohibition it keeps.** A sink may not be attached or detached *while the model is
     *  running*: a trajectory that starts at the middle of an episode has no predecessor for its
     *  first row and is worse than no trajectory at all. The invariant is that **the set of sinks
     *  is fixed for the duration of an experiment**, which leaves attaching before a run, or
     *  between two runs, free; and it is checkable, so it is checked here rather than promised in
     *  prose.
     *
     *  The element does not own [sink]. It calls `beginExperiment`/`endExperiment` around each
     *  run; `close()` belongs to whoever constructed it.
     *
     *  @throws IllegalStateException if the model is running, or if [sink] is already attached —
     *  a double attach would deliver every record to it twice, which no caller means.
     */
    fun attachTransitionSink(sink: TransitionSink) {
        requireNotRunning("transition sink attachment")
        check(!mySinks.contains(sink)) {
            "The sink is already attached to ${this.name}. Attaching it twice would deliver " +
                "every transition to it twice."
        }
        mySinks.add(sink)
    }

    /**
     *  Stop sending transitions to [sink]. Returns whether it was attached.
     *
     *  Not permitted while the model is running, for the same reason attachment is not: half a
     *  run's rows is not a shorter trajectory, it is a wrong one. The sink is *not* closed —
     *  detaching is the reverse of attaching, and the element never owned it.
     */
    fun detachTransitionSink(sink: TransitionSink): Boolean {
        requireNotRunning("transition sink detachment")
        return mySinks.remove(sink)
    }

    /** Detach every sink. Closes none of them, for the reason [detachTransitionSink] gives. */
    fun detachAllTransitionSinks() {
        requireNotRunning("transition sink detachment")
        mySinks.clear()
    }

    internal fun bind() {
        binding = DefaultActionBinding(this)
        ctx = MutableDecisionContext(this)
        rewards = RewardBinding(myRewardDecls.toList())
    }

    /**
     *  The deferred entry point's event. It drains the request queue: one event, however many
     *  requests were made at this instant.
     */
    private inner class DeferredDecisionAction : EventAction<Nothing>() {
        override fun action(event: KSLEvent<Nothing>) = drainRequests()
    }

    private val myDeferredAction = DeferredDecisionAction()

    /**
     *  Reasons requested since the last drain, in request order and without duplicates.
     *
     *  A `LinkedHashSet` rather than a list: two callers asking for the same thing describe the same
     *  state, and a label that repeated the reason would say something about the callers rather than
     *  about the decision. How many times it was asked for is [deferredRequestCount], which is kept
     *  separately so that the duplication is visible without being in the record.
     */
    private val myRequestQueue = LinkedHashSet<String>()
    private var myDeferredRequests: Int = 0
    private var myDrainOutstanding: Boolean = false
    private var myDrainInstant: Double = Double.NaN
    private var myDrainsThisInstant: Int = 0

    // ---- The invocation contract ---------------------------------------

    private var myInDecision: Boolean = false
    private var myLastDecisionReason: String = ""
    private var myIgnoredAfterEpisodeEnd: Int = 0

    /** The reason given to the most recent decision this element took. */
    val lastDecisionReason: String get() = myLastDecisionReason

    /**
     *  How many transitions this element discarded because they had no duration.
     *
     *  Two decisions at one instant bound a zero-length interval, which is discarded because a row
     *  with no duration carries no information and dividing by its `tau` is a division by zero. That
     *  is not an error — two demands arriving together, each triggering a review, is a correct model
     *  — but it *is* lossy: the earlier decision's action was applied and its transition is never
     *  recorded. A non-zero count says the trajectory is lossy at those points and the modeler judges
     *  whether it matters.
     *
     *  Readable rather than published: this subsystem adds nothing to a model's report.
     */
    val discardedZeroLengthCount: Int get() = myCensus.zeroLength

    /** How many decision requests arrived after the episode had already ended (see [decide]). */
    val ignoredAfterEpisodeEndCount: Int get() = myIgnoredAfterEpisodeEnd

    /**
     *  Take a decision now, on behalf of [reason].
     *
     *  **The caller owns the timing**. A modeler calls this at the point a decision is due —
     *  from an event action, or from a point in an entity's process — and the element runs the epoch
     *  algorithm synchronously against the state it finds.
     *
     *  **The caller warrants a consistent state.** The model is *not* guaranteed to be between
     *  events here, because the caller chose the moment. A call made partway through the caller's own
     *  update hands the policy a state no observer of the finished system would ever see, and that
     *  state is also written into the trajectory. Finish the update, then decide.
     *
     *  When in doubt, or when nobody is waiting for the answer, prefer [requestDecision].
     *
     *  Two calls at one instant are permitted and the second discards a zero-length transition; see
     *  [discardedZeroLengthCount]. A call arriving after the episode has already ended is **ignored**
     *  rather than obeyed — the decision sequence has finished, and applying an action after it would
     *  be the mistake step 5 of the epoch algorithm exists to prevent — and is counted by
     *  [ignoredAfterEpisodeEndCount].
     *
     *  @throws IllegalStateException before the replication's first event and outside a run; `Model.hasReplicationStarted`
     *  is the check.
     *  @throws ReentrantDecisionException if a decision is already in progress on this element.
     */
    fun decide(reason: String) {
        requireRunning("decide")
        runGuarded(reason, EpochProvenance.IMMEDIATE)
    }

    /**
     *  Ask for a decision at the current time, taken in an event of the element's own.
     *
     *  The epoch runs after the caller's event action completes, so the model is between events when
     *  the state is read and the caller need not warrant its consistency. Use it wherever a caller
     *  cannot vouch for the state it is calling from, or wherever nothing is waiting for the answer.
     *  It is also the repair for a lever write that wants a decision as a consequence of a decision:
     *  **it is re-entrancy-safe by construction**, because it only schedules.
     *
     *  The guarantee is real but weaker than a scheduled epoch's would be: a zero-delay event lands at the
     *  current time *later in the event order*, not at the end of the instant, so events already
     *  queued at this time with lower ids still run first.
     *
     *  @throws IllegalStateException before the replication's first event and outside a run; `Model.hasReplicationStarted`
     *  is the check.
     */
    fun requestDecision(reason: String) {
        requireRunning("requestDecision")
        // Nothing to defer to: the decision sequence has finished. Counted like an immediate call
        // made at the same point, rather than scheduling an event that is then ignored.
        if (myLastTermination != null) { myIgnoredAfterEpisodeEnd++; return }
        myDeferredRequests++
        myRequestQueue += reason
        if (!myDrainOutstanding) {
            myDrainOutstanding = true
            myDeferredAction.schedule(0.0, priority = myEpochPriority)
        }
    }

    /** The reasons requested and not yet decided on, in request order. */
    val pendingRequests: List<String> get() = myRequestQueue.toList()

    /** How many deferred requests have been made this replication, duplicates included. */
    val deferredRequestCount: Int get() = myDeferredRequests

    /**
     *  Take one decision for every request outstanding at this instant.
     *
     *  A deferred request is not a decision; it is a request for one, at the next moment the model is
     *  between events. Several requests name the same moment and describe the same state, and this
     *  element has one surface, one rule and one action vector — so there is nothing to make several
     *  decisions *about*, and one decision answers all of them. Their reasons travel together onto the
     *  row. A modeler who wants several decisions at one instant calls `decide` that many times, which
     *  is what it is for.
     */
    private fun drainRequests() {
        myDrainOutstanding = false
        if (myRequestQueue.isEmpty()) return

        if (time != myDrainInstant) { myDrainInstant = time; myDrainsThisInstant = 0 }
        myDrainsThisInstant++

        val batch = myRequestQueue.toList()
        myRequestQueue.clear()
        runGuarded(batch.joinToString(", "), EpochProvenance.DEFERRED)

        // Something asked for a decision DURING the decision. Once is ordinary — a lever write may
        // legitimately want a follow-up. Doing it every time is a runaway, which maxEpochs alone
        // would bound only as a hang rather than report as a fault. The clock has not moved, so the
        // count is a count of self-retriggering.
        if (myRequestQueue.isNotEmpty()) {
            if (myDrainsThisInstant >= MAX_DRAINS_PER_INSTANT) {
                throw RunawayDecisionRequestException(
                    this.name, time, myDrainsThisInstant, myRequestQueue.toList()
                )
            }
            myDrainOutstanding = true
            myDeferredAction.schedule(0.0, priority = myEpochPriority)
        }
    }

    /**
     *  The single door every entry point goes through, so that the re-entrancy refusal cannot be
     *  bypassed by adding a new one. The guard spans the **whole** algorithm rather than the apply
     *  step alone: a call from inside an observation read, or from the policy itself, would corrupt
     *  the decision context's staleness generation as well as the pending transition.
     */
    private fun runGuarded(reason: String, provenance: EpochProvenance) {
        if (myInDecision) throw ReentrantDecisionException(this.name, reason)
        if (myLastTermination != null) {
            myIgnoredAfterEpisodeEnd++
            return
        }
        myInDecision = true
        try {
            myLastDecisionReason = reason
            runEpoch(reason, provenance)
        } finally {
            myInDecision = false
        }
    }

    private fun readObservations(): DoubleArray =
        DoubleArray(myObservationDecls.size) { myObservationDecls[it].source.value }

    /** Do nothing, as each lever declared it. */
    internal fun neutralAction(): DoubleArray =
        DoubleArray(myLeverDecls.size) { myLeverDecls[it].neutralValue() }

    private fun runEpoch(reason: String, provenance: EpochProvenance) {
        // Step 1 — observe. ONE read, serving both the successor state of the transition that is
        // completing and the state of the decision about to be made: a catalog entry backed by a
        // computed lambda need not be pure, so reading twice could disagree with itself.
        val s = readObservations()

        // Step 2 — close the interval. One read of every reward source, differenced against the
        // baseline and adopted as the new one. `null` means there was no baseline — the first
        // epoch of an episode, or one invalidated by warm-up — which is NOT a reward of zero.
        val intervalReward = rewards.closeInterval()
        if (intervalReward != null) myAccruedReward += intervalReward

        // Step 3 — classify the ending. Before the emit, because `terminated` and `truncated` are
        // fields of the row step 4 writes.
        val terminal = myTerminalCondition?.invoke() == true
        val ending: TerminationSource? = when {
            terminal -> TerminationSource.NATURAL
            myEpochCount >= myMaxEpochs -> TerminationSource.MAX_EPOCHS
            else -> null
        }

        // Step 4 — emit the pending transition, or discard it. Three reasons to discard, and they
        // are separate facts rather than one: no predecessor at all, an interval whose reward is
        // not measurable, and an interval with no duration.
        emitPending(successor = s, reward = intervalReward, ending = ending)

        // Step 5 — stop if the episode ended. The replication continues; the decision sequence
        // does not, so nothing is decided and nothing is scheduled.
        if (ending != null) {
            myLastTermination = ending
            publishEstimand(ending)
            return
        }

        // Step 6 — decide and act. The context is open only for the duration of the call:
        // reading it afterwards throws rather than answering about a later epoch.
        // `finally`, so a rule that throws still leaves no live context behind.
        val view = ctx.open(time, time - myLastEpochTime, myEpochCount, reason)
        // The policy call neither advances the clock nor schedules events of its own, and this
        // enforces it. A rule that schedules is doing simulation from inside a decision: its effects
        // land in an interval nobody attributed, and the run stops being reproducible from its
        // declared inputs. Two long reads is the whole cost of knowing.
        val scheduledBefore = executive.numEventsScheduled
        val action = try {
            myPolicy.action(s, view)
        } catch (e: Throwable) {
            myLastTermination = TerminationSource.POLICY_ERROR
            throw e
        } finally {
            ctx.close()
        }
        if (executive.numEventsScheduled != scheduledBefore) {
            throw PolicyScheduledEventException(
                this.name, policyLabel, executive.numEventsScheduled - scheduledBefore
            )
        }
        // The plan that was actually applied. A transition records what was WRITTEN, not
        // what was asked for. The two differ whenever CLAMP_THEN_REJECT repaired the request or a
        // lever's feasible set was empty, and a trajectory whose action column did not produce its
        // reward column is not a trajectory.
        val applied: ActionPlan = when (val prepared = binding.prepare(action)) {
            is PreparedAction.Ready -> prepared.plan.also { binding.apply(it) }
            is PreparedAction.Invalid -> {
                if (myFeasibilityPolicy == FeasibilityPolicy.CLAMP_THEN_REJECT) {
                    val clamped = binding.clamp(action)
                    when (val second = binding.prepare(clamped)) {
                        is PreparedAction.Ready -> second.plan.also { binding.apply(it) }
                        is PreparedAction.Invalid -> throw ActionValidationException(second.violations)
                    }
                } else {
                    throw ActionValidationException(prepared.violations)
                }
            }
        }

        // Step 7 — carry forward and schedule. The proposed vector is kept only when it differs
        // from what was written, so a non-null `proposedAction` is a positive signal that the
        // request was repaired rather than a column that repeats `action` on every row.
        val appliedVector = applied.applied
        val proposed = if (action.contentEquals(appliedVector)) null else action.copyOf()
        myPending = Pending(s, appliedVector.copyOf(), proposed, applied.unavailable?.copyOf(),
            time, myEpochCount, reason, provenance)
        myEpochCount++
        myLastEpochTime = time
    }

    /**
     *  Per-rule accounting for [emitPending], so that the emission truth table is a
     *  *checked* property rather than one re-derived by reading two functions.
     *
     *  Counters accumulate over the element's lifetime, which is one model's, so they are
     *  per-experiment totals across replications. Nothing resets them: a fresh `Model` gives a
     *  fresh element, and that is the scope the table is stated at.
     *
     *  Internal rather than public. This is an accounting of an internal branch, not a published
     *  contract, and new public API is kept to what a modeler actually needs.
     */
    internal class EmissionCensus {
        var attempts: Int = 0
        var emitted: Int = 0
        var noPredecessor: Int = 0
        var noBaseline: Int = 0
        var zeroLength: Int = 0

        val discards: Int get() = noPredecessor + noBaseline + zeroLength

        override fun toString(): String =
            "attempts=$attempts emitted=$emitted noPredecessor=$noPredecessor " +
                "noBaseline=$noBaseline zeroLength=$zeroLength"
    }

    internal val myCensus = EmissionCensus()

    /**
     *  Step 4 of the epoch algorithm. Write the completed transition, or discard it for one of three reasons.
     *
     *  A discarded transition is not an error and not a row of zeros: a row carrying no duration
     *  carries no information and would bias any per-interval average, and a row
     *  whose reward could not be measured would report a number the model never produced.
     *
     *  **The order of the three tests is attributive, not merely procedural**. They
     *  short-circuit, so when more than one predicate holds the first one recorded is the reason.
     *  This is why discard 2 never fires: `rewards.invalidate()` is called at exactly two sites,
     *  `initialize()` and `warmUp()`, and both clear `myPending` in the same breath, so there is no
     *  reachable state in which a transition is pending while its baseline is not. It is kept as a
     *  guard on that two-site invariant, and `EmissionTruthTableTest` fails if it ever fires —
     *  which is the point of keeping an unreachable branch rather than deleting it.
     */
    private fun emitPending(successor: DoubleArray, reward: Double?, ending: TerminationSource?) {
        myCensus.attempts++
        val p = myPending ?: run { myCensus.noPredecessor++; return }   // discard 1: no predecessor
        myPending = null
        if (reward == null) {                     // discard 2: baseline invalidated, or none yet
            myCensus.noBaseline++
            return
        }
        val tau = time - p.time
        if (tau <= 0.0) {                         // discard 3: zero-length
            myCensus.zeroLength++
            return
        }
        myCensus.emitted++

        // Guard BEFORE constructing the record, the way every animation emission site does
        // (`if (sink.isActive) sink.emit(...)`), so that with nothing listening a transition costs
        // a couple of emptiness checks and no allocation.
        //
        // Placed AFTER the census, deliberately: `myCensus` is the emission truth table and
        // `EmissionTruthTableTest` reads it. A gate above this line would make the accounting
        // report zero emissions whenever no sink was attached, which is the accounting going blind
        // rather than the emission being cheap.
        //
        // The record has TWO consumers and the guard must name both. A `ManagedPolicyIfc` receives
        // `onTransition` — that is how a learning rule sees its own experience — and it
        // does so whether or not anyone is capturing. Gating on `isCaptured` alone would silently
        // stop feeding adaptive policies the moment a user removed a sink.
        val managed = myPolicy as? ManagedPolicyIfc
        if (!isCaptured && managed == null) return

        val record = TransitionRecord(
            elementName = this.name,
            replicationId = model.currentReplicationId,
            epochIndex = p.epochIndex,
            time = time,
            tau = tau,
            state = p.state,
            action = p.action,
            proposedAction = p.proposedAction,
            leverUnavailable = p.unavailable,
            reward = reward,
            successorState = successor,
            terminated = ending == TerminationSource.NATURAL,
            truncated = ending != null && ending != TerminationSource.NATURAL,
            source = ending,
            // From `p`, not from the epoch closing this interval: everything else on the row that
            // describes a decision -- state, action, proposedAction -- belongs to the epoch that
            // OPENED it.
            reason = p.reason,
            provenance = p.provenance
        )
        // Attachment order. Every attached sink receives every record; a sink that throws stops
        // the run, and that is the intended severity — a dropped training row is a silent data
        // defect that surfaces in somebody's learner three steps later, unlike a dropped animation
        // frame, which is why `AnimationSink` fails soft and this does not.
        for (s in mySinks) s.write(record)

        // The policy's own transition hook: a LookaheadPolicy holding a
        // LearnableValueApproximationIfc becomes an adaptive rule by forwarding this, which is one
        // class rather than a new concept.
        managed?.onTransition(record)
    }

    /**
     *  One observation of the estimand per replication, wherever the episode ends. Guarded because
     *  both step 5 and `replicationEnded()` can be the end, and a `Response` assigned twice would
     *  contribute two observations to the across-replication statistic.
     */
    private fun publishEstimand(source: TerminationSource) {
        if (myEstimandPublished) return
        myEstimandPublished = true
        myEstimand?.value = myAccruedReward
        (myPolicy as? ManagedPolicyIfc)?.afterEpisode(model.currentReplicationId, source)
    }

    // ---- Lifecycle ----------------------------------------------------
    override fun beforeExperiment() {
        // A managed policy acquires its per-experiment resources here, paired with the
        // afterExperiment() below on every run — so a model simulated three times sets the policy
        // up three times rather than leaving runs 2 and 3 to use what run 1 tore down.
        (myPolicy as? ManagedPolicyIfc)?.beforeExperiment()

        // Every attached sink is told the run is beginning, with the provenance a row needs in
        // order to be written without a live Model. The descriptor is computed here
        // rather than stored, so it cannot be stale, and provenance is delivered per
        // experiment rather than per attachment because two of its fields — the experiment name
        // and the policy label — differ between runs of one model.
        if (mySinks.isNotEmpty()) {
            val provenance = RunProvenance(
                modelName = model.name,
                experimentName = model.experimentName,
                elementName = this.name,
                policyLabel = policyLabel,
                descriptor = descriptor()
            )
            for (s in mySinks) s.beginExperiment(provenance)
        }
    }

    override fun initialize() {
        myEpochCount = 0
        myLastTermination = null
        myLastEpochTime = 0.0
        myPending = null
        myAccruedReward = 0.0
        myEstimandPublished = false
        myRequestQueue.clear()
        myDeferredRequests = 0
        myDrainOutstanding = false
        myDrainInstant = Double.NaN
        myDrainsThisInstant = 0
        // initialize() must NOT read reward sources. It runs in model-element
        // construction order, so reading a sibling's accumulated value here would make the
        // baseline depend on declaration order. It starts invalid and is taken at the first
        // epoch instead — which costs one discarded transition and buys order-independence.
        rewards.invalidate()
        (myPolicy as? ManagedPolicyIfc)?.beforeEpisode(model.currentReplicationId)
    }

    override fun warmUp() {
        // Discard the transition in flight and invalidate the baseline — the interval
        // straddling the warm-up is half pre-warm-up and reporting it would credit the estimand
        // with reward the run is meant to forget. Read nothing else: the epoch at this instant,
        // if any, has ALREADY run, because epochPriority sorts ahead of warmUpPriority and
        // build() checks that against the declared warmUpOrdering.
        myPending = null
        rewards.invalidate()
        myAccruedReward = 0.0
    }

    override fun replicationEnded() {
        // Close the final transition over the partial interval. `RUN_LENGTH` unless the
        // episode already ended, in which case step 5 recorded why and emitted its own row.
        if (myLastTermination == null) {
            val reward = rewards.closeInterval()
            if (reward != null) myAccruedReward += reward
            myLastTermination = TerminationSource.RUN_LENGTH
            emitPending(readObservations(), reward, TerminationSource.RUN_LENGTH)
        }
        publishEstimand(myLastTermination ?: TerminationSource.RUN_LENGTH)

        // With timing owned by the caller, an element that is never called simply reports
        // nothing, a silent failure. Warn rather than throw: zero decisions is a legitimate
        // outcome — a condition that never held — and refusing it would make a correct model fail.
        if (myEpochCount == 0) {
            ModelElement.logger.warn {
                "Decision element '${this.name}' took no decisions in replication " +
                    "${model.currentReplicationId}. If that is not intended, nothing is calling " +
                    "decide(reason) or requestDecision(reason) on it."
            }
        }
    }

    override fun afterExperiment() {
        // The element ends what the element BEGAN. It began each attached sink's experiment
        // in beforeExperiment(), so it ends each one here — and it does NOT close them: the sinks
        // were constructed and attached by the caller, so closing them belongs to the caller, the
        // way `ksl.observers.ResponseTrace` is closed by whoever constructed it. A sink that owns
        // a per-run resource releases it in endExperiment(); `RollingSink` is the
        // case where the element's sink really is the element's to close, and it closes its own.
        //
        // The policy is the same story for the same reason — the user constructed it and assigned
        // it — so the policy gets its per-experiment teardown here and its close() only when
        // replaced.
        //
        // Calling policy.close() here would make a second model.simulate() run against a policy
        // whose resources had been released, silently. A sweep and simulation optimization both
        // re-run one model, so that is the ordinary case rather than an exotic one.
        //
        // EVERY teardown is attempted and a failure in one does not prevent the others — which
        // matters because there can be several sinks: a first sink that fails to flush must
        // not leave a second one's file half-written.
        val failures = mutableListOf<Throwable>()
        runCatching { (myPolicy as? ManagedPolicyIfc)?.afterExperiment() }
            .exceptionOrNull()?.let { failures += it }
        for (s in mySinks) {
            runCatching { s.endExperiment() }.exceptionOrNull()?.let { failures += it }
        }
        if (failures.isNotEmpty()) {
            val first = failures.first()
            failures.drop(1).forEach { first.addSuppressed(it) }
            throw first
        }
    }
}

/**
 *  Checks box bounds and joint constraints, then plans the writes.
 */
internal class DefaultActionBinding(private val element: DecisionElement) : ActionBinding {

    private val myDecls: List<LeverDecl> get() = element.myLeverDecls

    /**
     *  The `CLAMP_THEN_REJECT` repair, applied only where it means something.
     *
     *  Clamping is `coerceIn` — numeric proximity — which presumes the domain is ORDERED.
     *  A `CATEGORICAL` lever's values are level indices standing for labels with no order,
     *  so coercing a request for level 9 into `fast` is not repair: it substitutes a
     *  category the rule never asked for. Such a lever is left untouched, so the re-prepare
     *  rejects it and the modeler is told rather than quietly obeyed.
     */
    fun clamp(action: DoubleArray): DoubleArray =
        DoubleArray(action.size) { i ->
            val d = myDecls[i]
            if (d.domain == LeverDomain.CATEGORICAL) return@DoubleArray action[i]
            val r = d.feasibleRange()
            // An empty set is left alone rather than mapped to NaN. `prepare` resolves such a
            // lever to its neutral and raises no violation, so there is nothing here to
            // repair; mapping it to NaN would make the re-prepare reject the value clamping had
            // just produced, turning "no action was possible" into a dead replication.
            if (r.isEmpty()) action[i] else action[i].coerceIn(r.start, r.endInclusive)
        }

    /**
     *  The declared unit, formatted for a message, or "" if none was declared.
     *
     *  Every number this class reports about a lever goes through here. A magnitude that
     *  looks wrong — 480 where 8 was meant — reads differently with "minutes" next to it than
     *  with nothing, and a violation message is the one place a units mistake reliably
     *  surfaces at all, since the library cannot detect one that never violates anything.
     */
    private fun LeverDecl.u(): String = if (unit == null) "" else " $unit"

    override fun prepare(action: DoubleArray): PreparedAction {
        val violations = mutableListOf<String>()
        if (action.size != myDecls.size) {
            return PreparedAction.Invalid(
                listOf("The policy returned ${action.size} values; ${myDecls.size} levers are declared.")
            )
        }
        // The resolved value of every lever, which is what the rule asked for except
        // where its feasible set was empty and the lever therefore takes its declared neutral.
        // An empty set is NOT a violation: it means no action was possible, which is a fact about
        // the epoch rather than a fault in the rule.
        val resolved = action.copyOf()
        var unavailable: BooleanArray? = null

        for ((i, d) in myDecls.withIndex()) {
            val v = action[i]
            // Envelope ∩ narrowed ∩ 𝒳(s), re-evaluated at every epoch.
            val range = d.feasibleRange()
            if (range.isEmpty()) {
                // Nothing to choose from. Take the neutral, record that it was forced, and do not
                // judge what the rule asked for — there was no value it could have named.
                val flags = unavailable ?: BooleanArray(myDecls.size).also { unavailable = it }
                flags[i] = true
                resolved[i] = d.neutralValue()
                continue
            }
            if (v.isNaN()) {
                violations += "'${d.name}' received NaN."
            } else if (v < range.start || v > range.endInclusive) {
                val why = when {
                    d.domain == LeverDomain.CATEGORICAL ->
                        " — the declared levels are ${d.levels}. Clamping does not apply to an " +
                            "unordered domain, so CLAMP_THEN_REJECT rejects here"
                    d.stateDependent -> " (the state-dependent set, inside the envelope " +
                        "[${d.modelLowerLimit}, ${d.modelUpperLimit}]${d.u()})"
                    else -> ""
                }
                violations += "'${d.name}' = $v${d.u()} is outside " +
                    "[${range.start}, ${range.endInclusive}]${d.u()}$why."
            } else if (d.domain == LeverDomain.INTEGER && v != Math.rint(v)) {
                violations += "'${d.name}' = $v${d.u()} is not integral, but the lever's domain is INTEGER."
            }
        }
        val index = myDecls.withIndex().associate { (i, d) -> d.name to i }
        for (c in element.myJointDecls) {
            // Over the RESOLVED values, not the requested ones: a constraint is a statement about
            // what the model will hold, and a lever forced to its neutral contributes the neutral.
            val sum = c.names.sumOf { n ->
                val i = index[n] ?: return PreparedAction.Invalid(listOf("Constraint names unknown lever '$n'."))
                resolved[i]
            }
            val total = c.totalFn()
            val what = if (c.stateDependent) "the state-dependent total" else "the declaration"
            // build() has already established that the summed levers agree on a unit, so
            // there is one unit for the sum and for the total, and naming it is honest.
            val cu = c.names.firstNotNullOfOrNull { n -> myDecls.first { it.name == n }.unit }
                ?.let { " $it" } ?: ""
            if (c.equality) {
                if (Math.abs(sum - total) > 1e-9) {
                    violations += "Sum of ${c.names} is $sum$cu; $what requires exactly $total$cu."
                }
            } else {
                if (sum > total + 1e-9) {
                    violations += "Sum of ${c.names} is $sum$cu; $what allows at most $total$cu."
                }
            }
        }
        if (violations.isNotEmpty()) return PreparedAction.Invalid(violations)

        // Plan. For a SETTING, a step whose target equals its source is ELIDED, not written:
        // writing a value back is not a no-op in KSL (TWResponse.assignValue collects an
        // observation and notifies observers regardless of whether the value changed).
        //
        // For a TRANSACTION the elision is not merely unnecessary, it is WRONG — two
        // consecutive orders of the same size are two orders, and skipping the second loses
        // one. A transaction has no reader at all (`Neutral.Value` carries none), so `from` is
        // NaN and the guard cannot fire; the kind test states the rule rather than relying on
        // that coincidence.
        val steps = mutableListOf<ActionPlan.Step>()
        val batched = element.myBatchDecls.flatMap { it.names }.toSet()
        for ((i, d) in myDecls.withIndex()) {
            // A batched lever is not written individually — its group is written as one act below.
            // The elision rule does not apply to it either: a batch receives every member's value,
            // including members that did not move, because `applyAll` is one call and cannot be
            // given a partial vector.
            if (d.name in batched) continue
            val from = element.catalog.actuator(d.name).let { a ->
                if (a is StatefulLeverActuator) a.currentValue() else Double.NaN
            }
            val to = resolved[i]
            if (d.kind == LeverKind.SETTING && !from.isNaN() && from == to) continue
            steps += ActionPlan.Step(d.name, from, to, element.catalog.actuator(d.name)!!)
        }
        // Decreases before increases: frees capacity before committing it. The ordering
        // is defined over SETTINGS; a transaction has no `from` to take a difference against,
        // so it keys 0.0 and — the sort being stable — transactions keep their declaration
        // order among the neutral moves.
        steps.sortBy { if (it.from.isNaN()) 0.0 else it.to - it.from }

        // Each declared group becomes one batch write, carrying its members' resolved values in
        // declaration order. A batch has no intermediate state, so it needs no place in the
        // decrease-before-increase ordering among its own members; between the batch and the
        // individual writes the groups go first, which is the conservative choice — a group that
        // exists because its members must move together is the part most likely to be the one a
        // constraint is about.
        val batches = element.myBatchDecls.map { b ->
            ActionPlan.Batch(b.names, DoubleArray(b.names.size) { k -> resolved[index.getValue(b.names[k])] }, b.applyAll)
        }
        return PreparedAction.Ready(ActionPlan(steps, resolved, unavailable, batches))
    }

    override fun apply(plan: ActionPlan) {
        for (b in plan.batches) {
            try {
                b.applyAll(b.values.copyOf())
            } catch (e: Throwable) {
                throw ActionApplicationException(
                    "Applying the batch ${b.names} = ${b.values.toList()} failed. A batch is one " +
                        "act by construction, so whether the model is partially mutated is the " +
                        "batch function's business rather than the element's.",
                    e
                )
            }
        }
        for (step in plan.steps) {
            try {
                step.actuator.apply(step.to)
            } catch (e: Throwable) {
                throw ActionApplicationException(
                    "Applying '${step.name}' = ${step.to} failed after ${plan.steps.indexOf(step)} " +
                        "of ${plan.steps.size} writes had been made. The model is partially mutated.",
                    e
                )
            }
        }
    }
}

/**
 *  The element's decision state, and the factory for the per-epoch views handed to
 *  rules. The constant half — names, constraints, narrowed bounds — is held here once and
 *  shared by every view.
 *
 *  **The aliasing hazard is closed here rather than documented.** The failure it invites is
 *  silent: a rule that stashes the context and reads `simulationTime` later gets a
 *  well-formed number belonging to a different decision.
 *
 *  What a rule receives is an [EpochContext] stamped with the generation it was minted for.
 *  Every epoch-scoped read compares that stamp against the generation currently live and
 *  throws [StaleDecisionContextException] if they differ. A bare "is an epoch open?" flag
 *  would not do: it catches a read after the run, but a context stashed at epoch 1 and read
 *  during epoch 5 would find an epoch open and answer about epoch 5. The stamp is what makes
 *  the two cases distinguishable, and it is why the counter is on the view rather than here.
 *
 *  The cost is one small object per decision, plus the [ActionSet] that belongs to it, and it
 *  buys a named failure in place of a wrong answer.
 */
internal class MutableDecisionContext(private val element: DecisionElement) {

    // ---- The declared shape. Constant; computed once; shared by every view. Retaining
    // these is legitimate, so nothing guards them.
    val elementName: String = element.name
    val modelName: String = element.model.name
    val observationNames: List<String> = element.myObservationDecls.map { it.name }
    val leverNames: List<String> = element.myLeverDecls.map { it.name }
    val observationUnits: List<String?> = element.myObservationDecls.map { it.unit }
    val leverUnits: List<String?> = element.myLeverDecls.map { it.unit }
    val constraints: List<JointConstraint> = element.myJointConstraints.toList()

    // ---- Liveness. `myGeneration` counts decisions; `myLive` is the one being served, or -1.
    private var myGeneration: Long = 0L
    private var myLive: Long = -1L

    var simulationTime: Double = 0.0
        private set
    var intervalSinceLastEpoch: Double = 0.0
        private set
    var epochIndex: Int = 0
        private set
    var reason: String = ""
        private set

    val owner: DecisionElement get() = element

    internal fun check(stamp: Long, member: String) {
        if (stamp != myLive) throw StaleDecisionContextException(elementName, member, myGeneration - stamp)
    }

    /** Mint the view for this decision. */
    internal fun open(now: Double, sinceLast: Double, index: Int, why: String): DecisionContext {
        myGeneration++
        myLive = myGeneration
        simulationTime = now
        intervalSinceLastEpoch = sinceLast
        epochIndex = index
        reason = why
        return EpochContext(this, myGeneration)
    }

    internal fun close() {
        myLive = -1L
    }
}

/**
 *  What a rule is handed: the element's decision state, stamped with the generation this
 *  view was minted for.
 *
 *  The declared-shape members delegate without checking — they are constant for the life of
 *  the element, so a rule that keeps the lever names is doing nothing wrong. Everything that
 *  means something different at the next epoch checks first.
 */
internal class EpochContext(
    private val state: MutableDecisionContext,
    private val stamp: Long
) : DecisionContext {

    private val myElement get() = state.owner

    private fun live(member: String) = state.check(stamp, member)

    // ---- Epoch-scoped.
    override val simulationTime: Double
        get() { live("simulationTime"); return state.simulationTime }
    override val intervalSinceLastEpoch: Double
        get() { live("intervalSinceLastEpoch"); return state.intervalSinceLastEpoch }
    override val epochIndex: Int
        get() { live("epochIndex"); return state.epochIndex }
    override val reason: String
        get() { live("reason"); return state.reason }
    override val remainingRunLength: Double
        get() { live("remainingRunLength"); return myElement.model.lengthOfReplication - state.simulationTime }
    override val replicationId: Int
        get() { live("replicationId"); return myElement.model.currentReplicationId }

    // ---- The declared shape. Constant; unguarded.
    override val elementName: String get() = state.elementName
    override val modelName: String get() = state.modelName
    override val observationNames: List<String> get() = state.observationNames
    override val leverNames: List<String> get() = state.leverNames
    override val observationUnits: List<String?> get() = state.observationUnits
    override val leverUnits: List<String?> get() = state.leverUnits
    override val constraints: List<JointConstraint> get() = state.constraints

    override val leverBounds: List<ClosedFloatingPointRange<Double>>
        get() = myElement.myLeverDecls.map { it.lowerBound..it.upperBound }

    /**
     *  The total governing this lever **as it stands now**. Once a budget can itself be a
     *  state the declared total and the current total are different numbers, and
     *  a policy allocating within the budget needs the current one — the declared envelope
     *  is still available through [constraints]. Returning the declared value here would
     *  hand every allocating rule an upper bound and call it the budget.
     *
     *  Epoch-scoped for exactly that reason: a state-dependent total read after the epoch is
     *  a number about a different state.
     *
     *  There is at most one such constraint: `build()` rejects a lever named by two,
     *  because this accessor returns one number and could otherwise return
     *  whichever was declared first. So `firstOrNull` here is `theOnlyOneOrNull`.
     */
    override fun budgetTotal(leverIndex: Int): Double? {
        live("budgetTotal")
        val name = leverNames[leverIndex]
        val d = myElement.myJointDecls.firstOrNull { it.names.contains(name) } ?: return null
        return d.totalFn()
    }

    // ---- The feasible set 𝒳(s) as an object. It carries this view's stamp too:
    // 𝒳(s) is a function of the state, so a retained ActionSet is the same hazard, and
    // guarding only the getter that hands it out would leave the door open.
    private val myActions: ActionSet = ElementActionSet(myElement) { m -> live("actions.$m") }

    override val actions: ActionSet
        get() { live("actions"); return myActions }

    override val currentAction: DoubleArray
        get() {
            live("currentAction")
            return DoubleArray(myElement.myLeverDecls.size) { i ->
                val a = myElement.catalog.actuator(myElement.myLeverDecls[i].name)
                if (a is StatefulLeverActuator) a.currentValue() else Double.NaN
            }
        }

    override val neutralAction: DoubleArray
        get() { live("neutralAction"); return myElement.neutralAction() }
}

@DslMarker
annotation class KSLDecisionDsl

/** Entry point, shaped like ModelElement.queueingNetwork. */
fun ModelElement.decisionElement(
    name: String,
    block: DecisionElementBuilder.() -> Unit
): DecisionElement {
    val element = DecisionElement(this, name)
    val builder = DecisionElementBuilder(element)
    builder.block()
    return builder.build()
}

@KSLDecisionDsl
class DecisionElementBuilder internal constructor(
    private val element: DecisionElement
) {    fun observe(source: ResponseIfc, unit: String? = null) = observe(source, source.name, unit)

    fun observe(source: ResponseIfc, alias: String, unit: String? = null) {
        // ResponseIfc carries ValueIfc, NOT GetValueIfc: KSL has two interfaces declaring
        // `val value: Double` and they are unrelated. The catalog is typed on GetValueIfc,
        // so a response must be adapted.
        element.myObservationDecls += ObservationDecl(alias, GetValueIfc { source.value }, unit)
    }

    fun observe(name: String, unit: String? = null, source: GetValueIfc) {
        element.myObservationDecls += ObservationDecl(name, source, unit)
    }

    // Each returns the declared lever's identity, for use by budget/atMost and by
    // DecisionElement.narrow. Generic in the owner so the setter receiver resolves.
    //
    // [neutral] is REQUIRED and says what this lever does when a rule declines to act on it.
    // `Neutral.Current { … }` makes it a SETTING and carries the reader; the reader is not a
    // separate optional argument, because a setting without one cannot answer `currentAction`
    // and the do-nothing baseline could not hold it where it stands. `Neutral.Value(0.0)`
    // makes it a TRANSACTION, for which there is nothing to read and doing nothing is an
    // action with a declared amount.
    fun <T : ModelElement> lever(
        owner: T,
        limits: IntRange,
        neutral: Neutral<T>,
        alias: String? = null,
        unit: String? = null,
        bounds: (T.() -> ClosedFloatingPointRange<Double>)? = null,
        set: T.(Double) -> Unit
    ): LeverRef = declare(
        owner, LeverDomain.INTEGER, limits.first.toDouble(), limits.last.toDouble(), null, alias,
        unit, bounds, neutral, set
    )

    fun <T : ModelElement> lever(
        owner: T,
        limits: ClosedFloatingPointRange<Double>,
        neutral: Neutral<T>,
        alias: String? = null,
        unit: String? = null,
        bounds: (T.() -> ClosedFloatingPointRange<Double>)? = null,
        set: T.(Double) -> Unit
    ): LeverRef = declare(
        owner, LeverDomain.CONTINUOUS, limits.start, limits.endInclusive, null, alias,
        unit, bounds, neutral, set
    )

    fun <T : ModelElement> lever(
        owner: T,
        levels: List<String>,
        neutral: Neutral<T>,
        alias: String? = null,
        unit: String? = null,
        bounds: (T.() -> ClosedFloatingPointRange<Double>)? = null,
        set: T.(Double) -> Unit
    ): LeverRef = declare(
        owner, LeverDomain.CATEGORICAL, 0.0, (levels.size - 1).toDouble(), levels, alias,
        unit, bounds, neutral, set
    )

    private fun <T : ModelElement> declare(
        owner: T,
        domain: LeverDomain,
        lower: Double,
        upper: Double,
        levels: List<String>?,
        alias: String?,
        unit: String?,
        bounds: (T.() -> ClosedFloatingPointRange<Double>)?,
        neutral: Neutral<T>,
        set: T.(Double) -> Unit
    ): LeverRef {
        require(lower <= upper) { "Lever limits for '${alias ?: owner.name}' are unordered: [$lower, $upper]" }
        val name = alias ?: owner.name
        require(element.myLeverDecls.none { it.name == name }) { "Lever '$name' is declared twice." }
        // The reader and the kind both come out of `neutral`, which is why they cannot
        // disagree. A CATEGORICAL transaction is refused: doing nothing to an unordered lever
        // is not a number, and `Neutral.Value` would have to name a level index, which is the
        // same category error the clamp refuses to make on a categorical lever.
        if (domain == LeverDomain.CATEGORICAL && neutral is Neutral.Value) {
            throw IllegalArgumentException(
                "Lever '$name' is CATEGORICAL and declares Neutral.Value(${neutral.amount}). A " +
                    "categorical lever's values are labels with no arithmetic, so a neutral " +
                    "AMOUNT means nothing, for the same reason clamping does not apply to one. " +
                    "Declare Neutral.Current { … } naming the level in force."
            )
        }
        element.myLeverDecls += LeverDecl(
            name = name,
            owner = owner,
            domain = domain,
            kind = when (neutral) {
                is Neutral.Current -> LeverKind.SETTING
                is Neutral.Value -> LeverKind.TRANSACTION
            },
            modelLowerLimit = lower,
            modelUpperLimit = upper,
            levels = levels,
            write = { v -> owner.set(v) },
            read = when (neutral) {
                is Neutral.Current -> ({ neutral.read(owner) })
                is Neutral.Value -> null
            },
            neutralValue = when (neutral) {
                is Neutral.Current -> ({ neutral.read(owner) })
                is Neutral.Value -> ({ neutral.amount })
            },
            boundsFn = if (bounds == null) null else ({ owner.bounds() }),
            unit = unit
        )
        return LeverRef(element.name, name)
    }

    /**
     *  Declare that a group of already-declared levers must be written **as one act**.
     *
     *  The element's ordering rule (decreases before increases) keeps the common case feasible at
     *  every intermediate point, and that is not the same as atomicity: between two writes a joint
     *  constraint can be momentarily violated, and a model that observes itself mid-action can see
     *  it. `batchLever` is the escape hatch for the cases where that matters. The library cannot
     *  provide atomicity itself — the writes have synchronous consequences inside the model, so
     *  buffering them under a lock would not help — so the model author supplies the one function
     *  that moves the whole group, and the element calls it once.
     *
     *  [applyAll] receives the group's values in the order the refs were given here, which is the
     *  same positional convention every other array crossing this boundary uses. It
     *  receives a value for **every** member, including members that did not move: a batch is one
     *  call and cannot be handed a partial vector, so the elision rule that applies to individual
     *  settings does not apply within a group.
     *
     *  Validation and feasibility are unchanged. A batched lever is checked against its domain,
     *  envelope, narrowing, state-dependent set and any joint constraint exactly as an unbatched
     *  one is, and a rejected action writes nothing at all — batching changes *how* the values
     *  reach the model, not *whether* they are allowed to.
     */
    fun batchLever(vararg levers: LeverRef, applyAll: (DoubleArray) -> Unit) {
        require(levers.size >= 2) {
            "batchLever needs at least two levers; a group of one is an ordinary lever and " +
                "declaring it as a batch would only remove the elision that keeps a setting " +
                "already at its target from being written again."
        }
        val names = levers.map { ref ->
            require(ref.elementName == element.name) {
                "batchLever was given a lever from decision element '${ref.elementName}' and this " +
                    "is '${element.name}'. Ask this element for its own: leverRef(\"${ref.declaredName}\")."
            }
            ref.declaredName
        }
        val declared = element.myLeverDecls.map { it.name }.toSet()
        val unknown = names.filterNot { it in declared }
        require(unknown.isEmpty()) {
            "batchLever names $unknown, which ${if (unknown.size == 1) "is" else "are"} not " +
                "declared. Declared: $declared. Declare the levers first, then group them."
        }
        require(names.toSet().size == names.size) {
            "batchLever names the same lever more than once: $names. A lever gets one value per " +
                "epoch, so it can appear in a group once."
        }
        val alreadyBatched = element.myBatchDecls.flatMap { it.names }.toSet()
        val overlap = names.filter { it in alreadyBatched }
        require(overlap.isEmpty()) {
            "$overlap already belong(s) to another batch. A lever is written by exactly one act, " +
                "so it can be in at most one group."
        }
        element.myBatchDecls += DecisionElement.BatchDecl(names, applyAll)
    }

    /**
     *  Names for a constraint, refusing a ref that belongs to a different element.
     *
     *  `build()` already rejects a name this element does not declare, which catches a foreign ref
     *  whose alias is unique. It does *not* catch one whose alias happens to match — an
     *  ordinary case, since two instances of a subsystem declare the same aliases — and
     *  that is the one where the constraint would have been built over the right name for the
     *  wrong reason.
     */
    private fun namesOf(levers: Array<out LeverRef>): List<String> {
        for (l in levers) {
            require(l.elementName == element.name) {
                "Constraint names lever '${l.declaredName}' of decision element " +
                    "'${l.elementName}', but this is '${element.name}'. A constraint may only " +
                    "join levers of the element that declares it."
            }
        }
        return levers.map { it.declaredName }
    }

    fun budget(vararg levers: LeverRef, total: Double) {
        val names = namesOf(levers)
        element.myJointConstraints += SumEquals(names, total)
        element.myJointDecls += DecisionElement.JointDecl(true, names, { total }, false)
    }

    fun atMost(vararg levers: LeverRef, total: Double) {
        val names = namesOf(levers)
        element.myJointConstraints += SumAtMost(names, total)
        element.myJointDecls += DecisionElement.JointDecl(false, names, { total }, false)
    }

    /**
     *  A budget that is itself a state — "ship no more than is on hand". The
     *  descriptor records [envelope] as the declared total and flags the constraint
     *  state-dependent, because a serialized descriptor cannot carry a lambda.
     */
    fun budget(vararg levers: LeverRef, envelope: Double, total: () -> Double) {
        val names = namesOf(levers)
        element.myJointConstraints += SumEquals(names, envelope)
        element.myJointDecls += DecisionElement.JointDecl(true, names, total, true)
    }

    fun atMost(vararg levers: LeverRef, envelope: Double, total: () -> Double) {
        val names = namesOf(levers)
        element.myJointConstraints += SumAtMost(names, envelope)
        element.myJointDecls += DecisionElement.JointDecl(false, names, total, true)
    }

    /**
     *  Declare a reward term: a rate times an accumulated quantity, differenced between epochs.
     *
     *  **The source type is `ResponseCIfc`, not `ResponseIfc`.** Only the former carries
     *  `withinReplicationStatistic`, which is what "accumulated" means for a response — so a
     *  source that cannot answer is refused by the compiler rather than at construction. See the
     *  `Counter` overload: it needs one because a counter accumulates somewhere else entirely.
     *
     *  [kind] is normally omitted and inferred from the source. Stating it turns an assumption
     *  about the source's type into a claim `build()` checks.
     */
    fun reward(
        source: ResponseCIfc, rate: Double,
        sense: RewardSense = RewardSense.COST, alias: String? = null,
        kind: RewardKind? = null
    ): RewardRef = declareReward(source, source.name, rate, sense, alias, kind)

    /** As above, for a `Counter` — whose accumulation is its `value`. */
    fun reward(
        source: CounterCIfc, rate: Double,
        sense: RewardSense = RewardSense.COST, alias: String? = null,
        kind: RewardKind? = null
    ): RewardRef = declareReward(source, source.name, rate, sense, alias, kind)

    private fun declareReward(
        source: Any, sourceName: String, rate: Double,
        sense: RewardSense, alias: String?, kind: RewardKind?
    ): RewardRef {
        val name = alias ?: sourceName
        require(element.myRewardDecls.none { it.name == name }) { "Reward term '$name' is declared twice." }
        checkRewardKind(kind, source, name)
        element.myRewardDecls += RewardDecl(
            name = name,
            kind = inferRewardKind(source),
            // The sign is applied ONCE, here, so nothing downstream flips it again.
            signedRate = if (sense == RewardSense.COST) -rate else rate,
            declaredRate = rate,
            sense = sense,
            source = rewardSourceFor(source),
            sourceRef = sourceRefFor(source)
        )
        return RewardRef(element.name, name)
    }

    var myEpochPriority: Int
        get() = element.myEpochPriority
        set(value) { element.myEpochPriority = value }

    /**
     *  Which runs first when an epoch coincides with this element's warm-up.
     *  `build()` checks [myEpochPriority] against the element's `warmUpPriority` and rejects
     *  a combination that contradicts what is declared here.
     */
    var myWarmUpOrdering: WarmUpOrdering
        get() = element.myWarmUpOrdering
        set(value) { element.myWarmUpOrdering = value }

    /**
     *  A cap on decisions per episode. Must be positive: `maxEpochs(0)` ends the episode at the
     *  first epoch before any decision is taken, so the run completes, reports an estimand of
     *  zero, and contains no decisions — with nothing to say it went wrong.
     */
    fun maxEpochs(n: Int) {
        require(n > 0) { "maxEpochs must be > 0, but maxEpochs($n) was declared." }
        element.myMaxEpochs = n
    }
    fun terminalWhen(condition: () -> Boolean) { element.myTerminalCondition = condition }

    var feasibility: FeasibilityPolicy
        get() = element.feasibilityPolicy
        set(value) { element.feasibilityPolicy = value }

    var policy: PolicyIfc? = null

    /**
     *  Where this element's transitions go. The factory is called once per experiment,
     *  at `beforeExperiment()`, with the provenance a row needs to be written without a live
     *  `Model` — which is what lets a sink be tested standalone or write from another thread. The
     *  sink it returns is opened and closed for you, per experiment.
     *
     *  This is the *declared* form of capture, for a model that always records. It is one line
     *  over the general mechanism — it attaches a [RollingSink] — and not the only way in:
     *  [DecisionElement.attachTransitionSink] adds a sink to a model that is already built, from
     *  `main()` or from a tool layer, and [ksl.modeling.decision.capture.DecisionCapture] does it
     *  for every decision element in a model at once.
     *
     *  Calling it twice attaches two sinks and both record, which is what it reads as.
     */
    fun captureTo(factory: (RunProvenance) -> TransitionSink) {
        element.attachTransitionSink(RollingSink(factory))
    }

    internal fun build(): DecisionElement {
        require(policy != null) { "A decision element requires a policy." }
        require(element.myObservationDecls.isNotEmpty()) { "A decision element requires at least one observation." }
        require(element.myLeverDecls.isNotEmpty()) { "A decision element requires at least one lever." }
        // No epoch timing is required: with the caller owning the timing, an element is *supposed*
        // to declare none and be driven by decide(reason). An element that is never driven is
        // caught where that can actually be observed -- the zero-epoch diagnostic in
        // replicationEnded() -- rather than guessed at from the declaration.
        val declared = element.myLeverDecls.map { it.name }.toSet()
        for (c in element.myJointConstraints) {
            for (n in c.names) {
                require(n in declared) { "Constraint names lever '$n', which is not declared. Declared: $declared" }
            }
        }
        // A joint constraint SUMS its levers, so summing levers measured
        // in different things is an arithmetic error, not a modelling preference. This is the
        // one place the library can check a unit against something, because it is the one
        // place units are combined. Levers that declare no unit are skipped — `unit` is
        // optional, and an optional field cannot be the basis of a mandatory check.
        for ((k, c) in element.myJointDecls.withIndex()) {
            val declared = c.names.mapNotNull { n ->
                element.myLeverDecls.first { it.name == n }.unit?.let { u -> n to u }
            }
            val distinct = declared.map { it.second }.distinct()
            require(distinct.size <= 1) {
                "The constraint `${c.describe()}` sums levers measured in different units: " +
                    declared.joinToString(", ") { "${it.first} in ${it.second}" } +
                    ". A sum of quantities in different units is not a quantity, so no total " +
                    "can be right for it. Declare one unit for all of them, or express the " +
                    "intent as ${distinct.size} separate constraints."
            }
            if (distinct.size == 1 && declared.size < c.names.size) {
                // Not an error: `unit` is optional and a partial declaration is a legitimate
                // half-step. But it does mean the check above only covered part of the sum.
                element.myPartiallyUnitedConstraints += k
            }
        }
        // One lever, one joint total. `budgetTotal` returns a single
        // number, so a lever named by two constraints hands an allocating rule whichever
        // was declared first and gives it no way to act on the other. Refuse at
        // construction, naming both, as every other declaration error does.
        for (n in declared) {
            val owning = element.myJointDecls.filter { n in it.names }
            require(owning.size <= 1) {
                "Lever '$n' is named by ${owning.size} joint constraints: " +
                    owning.joinToString("; ") { it.describe() } +
                    ". A lever has one budget — `budgetTotal` returns a single number, so a " +
                    "rule allocating '$n' would see only the first of these and could not " +
                    "honour the rest. Express the intent as one constraint over '$n', or " +
                    "split '$n' into one lever per constraint."
            }
        }
        // The declared ordering must match the numbers that produce it.
        val epochP = element.myEpochPriority
        val warmP = element.warmUpPriority
        when (element.myWarmUpOrdering) {
            WarmUpOrdering.EPOCH_FIRST -> require(epochP < warmP) {
                "Element '${element.name}' declares warmUpOrdering = EPOCH_FIRST, but its epoch " +
                    "priority ($epochP) does not sort ahead of its warm-up priority ($warmP), so " +
                    "the epoch at a coinciding instant would run AFTER the warm-up. Lower the " +
                    "epoch priority, or declare WARM_UP_FIRST if that is what you mean."
            }
            WarmUpOrdering.WARM_UP_FIRST -> require(epochP > warmP) {
                "Element '${element.name}' declares warmUpOrdering = WARM_UP_FIRST, but its epoch " +
                    "priority ($epochP) sorts ahead of its warm-up priority ($warmP), so the epoch " +
                    "would run BEFORE the warm-up."
            }
        }
        element.buildCatalog()
        element.createEstimand()
        element.bind()
        element.policy = policy!!
        return element
    }
}
