package ksl.utilities.distributions.fitting.mixture

import ksl.utilities.distributions.fitting.mixture.partition.JenksPartitionGenerator
import ksl.utilities.distributions.fitting.mixture.partition.PartitionGeneratorIfc
import ksl.utilities.distributions.fitting.mixture.refine.BreakShiftRefiner
import ksl.utilities.distributions.fitting.mixture.refine.PartitionRefinerIfc
import ksl.utilities.distributions.fitting.mixture.refine.RefinementResult
import java.util.Collections

/** One request a spy generator received. */
data class GenerateCall(val numObservations: Int, val numGroups: Int, val minimumGroupSize: Int, val minimumDistinctValues: Int)

/** A Jenks generator that records every request, so a test can see what a refit asked for. */
class SpyGenerator : PartitionGeneratorIfc {
    val calls: MutableList<GenerateCall> = Collections.synchronizedList(mutableListOf())
    private val jenks = JenksPartitionGenerator()
    override val name: String = "Spy"

    override fun generate(sortedData: DoubleArray, numGroups: Int, certificate: AdmissibilityCertificate): DataPartition? {
        calls.add(GenerateCall(sortedData.size, numGroups, certificate.minimumGroupSize, certificate.minimumDistinctValues))
        return jenks.generate(sortedData, numGroups, certificate)
    }
}

/** The default refiner, counting its refinements. */
class SpyRefiner : PartitionRefinerIfc {
    @Volatile
    var numRefinements: Int = 0
    private val inner = BreakShiftRefiner()
    override val name: String = "SpyRefiner"

    override fun refine(
        sortedData: DoubleArray,
        initial: DataPartition,
        certificate: AdmissibilityCertificate,
        fitter: ComponentFitterIfc
    ): RefinementResult {
        numRefinements++
        return inner.refine(sortedData, initial, certificate, fitter)
    }
}

/** The default fitter, counting the new samples it was asked to start. */
class SpyFitter(private val inner: ComponentFitterIfc = PDFComponentFitter()) : ComponentFitterIfc {
    @Volatile
    var numNewSamples: Int = 0
    @Volatile
    var numGroupFits: Int = 0

    override fun forNewSample(): ComponentFitterIfc {
        numNewSamples++
        return this
    }

    override fun fitGroup(sortedData: DoubleArray, startIndex: Int, endIndex: Int): GroupFitResult {
        numGroupFits++
        return inner.fitGroup(sortedData, startIndex, endIndex)
    }
}
