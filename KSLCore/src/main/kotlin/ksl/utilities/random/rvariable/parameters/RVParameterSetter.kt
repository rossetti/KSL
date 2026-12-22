/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2023  Manuel D. Rossetti, rossetti@uark.edu
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package ksl.utilities.random.rvariable.parameters

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import ksl.modeling.variable.RandomVariable
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.simulation.ModelElementHierarchy
import ksl.simulation.ModelInputKind
import ksl.utilities.collections.KSLMaps
import ksl.utilities.collections.toJson
import ksl.utilities.random.RandomIfc
import ksl.utilities.random.rvariable.ParameterizedRV
import java.lang.StringBuilder

/**
 *  The values of one double-array parameter of a random variable, as a run records them.
 *
 *  @property clazzName the random variable's class, such as "DEmpiricalRV"
 *  @property elementId the id of the model element that is the random variable
 *  @property rvName the name of the random variable
 *  @property paramName the name of the parameter
 *  @property values the parameter's values, in order
 */
data class RVArrayParameterData(
    val clazzName: String,
    val elementId: Int,
    val rvName: String,
    val paramName: String,
    val values: List<Double>
)

/**
 *  A data transfer class holding the information about a random
 *  variable's parameters. Used primarily to store the data within
 *  the KSL database.
 *
 *  The trailing `parentElement*` fields and [elementPath] surface the
 *  random variable's location in the model element tree, parallel to
 *  the hierarchy fields on [ksl.controls.ControlData].  GUI consumers
 *  (e.g. an RV-overrides panel) can render an *Owner* column and
 *  group by parent without re-walking the model graph.  Populated by
 *  [RVParameterSetter.extractParameters]; all four default so older
 *  snapshots predating the fields still deserialize cleanly.
 *
 *  @property clazzName runtime class name of the parameterized random
 *    variable (e.g. `"ExponentialRV"`).
 *  @property elementId id of the random variable itself
 *    (`RandomVariable.id`, not the owner's id).
 *  @property dataType `"DOUBLE"` or `"INTEGER"` — the expected type
 *    of [paramValue] when the parameter is set back.
 *  @property rvName the random variable's name as registered in the
 *    model.
 *  @property paramName parameter key on the parameterized RV
 *    (e.g. `"mean"`).
 *  @property paramValue current parameter value at snapshot time.
 *  @property parentElementName name of the model element that owns
 *    the random variable (its `parent`).  `null` only if the RV's
 *    parent could not be resolved (the Model itself is reported as
 *    the parent for top-level RVs, mirroring the controls convention).
 *  @property parentElementId id of the owning model element.
 *  @property parentElementType simple class name of the owning
 *    model element.
 *  @property elementPath ancestor names from the model root down to
 *    (but not including) the owning element, also excluding the Model
 *    itself.  Empty when the owner is a direct child of the Model.
 */
@Serializable
data class RVParameterData(
    val clazzName: String,
    val elementId: Int,
    val dataType: String,
    val rvName: String,
    val paramName: String,
    val paramValue: Double,
    val parentElementName: String? = null,
    val parentElementId: Int? = null,
    val parentElementType: String? = null,
    val elementPath: List<String> = emptyList()
)

/**
 *  The purpose of this class is to work with a model instance to
 *  facilitate the changes of parameters associated with random variables.
 *  The parameters of random variables can be changed and then applied
 *  to the model. A change in the underlying data is not applied to the
 *  associated model until explicitly applied to the model.
 *
 */
class RVParameterSetter(private val model: Model) {

    /**
     *  The key to this map is the unique name of the random variable
     *  within the model. The associated value is an instance of
     *  RVParameters, which can be used to get the associated parameters
     *  and to change the parameter values.
     *  The map cannot be modified, but the values can be retrieved and changed
     *  as needed. Changing the values has no effect within the model until they are applied.
     *
     * @return parameters for every parameterized random variable within the model
    */
    val rvParameters: Map<String, RVParameters>

    /**
     *  The parameters held by the model in a list of a data class
     */
    val rvParametersData: List<RVParameterData>
        get() = extractParameters().second

    /**
     *  The double-array parameter values the model holds, one record per parameter, as a run records them; like
     *  the scalar parameters in [rvParametersData], they are read from each random variable's current source
     */
    val rvArrayParametersData: List<RVArrayParameterData>
        get() {
            val ids = model.randomVariables().associate { it.name to it.id }
            return extractParameters().first.flatMap { (name, parameters) ->
                parameters.extractArrayParameterData(ids[name] ?: -1, name)
            }
        }

    /**
     *  The parameters each random variable had when it was last brought in line with this setter: when the
     *  setter was made, or when a staged change was applied. A variable whose staged parameters equal these
     *  has nothing staged. Separate copies, sharing nothing with [rvParameters].
     */
    private val myBaseline: MutableMap<String, RVParameters>

    init{
        val pair = extractParameters()
        rvParameters = pair.first
        // parameters returns a fresh copy each time, so a second extraction shares nothing with the first
        myBaseline = extractParameters().first.toMutableMap()
    }

    /**
     *  The model element name of the associated model
     */
    val modelName: String = model.name

    /**
     *  The id of the associated model
     */
    val modelId: Int = model.id

    override fun toString(): String {
        val sb = StringBuilder()
        sb.appendLine("Model: $modelName")
        sb.appendLine("Model Id: $modelId")
        sb.appendLine("Parameters:")
        for((key, value) in rvParameters){
            sb.appendLine("Random variable name: $key")
            sb.appendLine(value)
        }
        return sb.toString()
    }

    /**
     *   Constructs a map of maps that contains the model elements that have random variables
     *   and the parameters associated with the random variables.  The outer map is keyed
     *   by the model element name that contains the random variables.  The inner map
     *   holds the pairs (random variable name, RVParameters). That is, the inner map
     *   is keyed by the name of the random variable, with the associated datum as
     *   an instance of RVParameters.  From the RVParameters instance, clients can inspect and set
     *   the parameters of the random variable. The inner map will hold only those
     *   random variables that are parameterized, i.e., ParameterizedRV descended.
     */
    fun rvParametersByElementName() : Map<String, Map<String, RVParameters>> {
        val rvList: List<RandomVariable> = model.randomVariables()
        val mapByParent = mutableMapOf<String, MutableMap<String, RVParameters>>()
        for (rv in rvList) {
            val rs: RandomIfc = rv.initialRandomSource
            if (rs is ParameterizedRV) {
                val pn  = rv.parentName
                if (pn == null){
                    // this must be Model
                    if (!mapByParent.containsKey("MainModel")){
                        mapByParent["MainModel"] = mutableMapOf<String, RVParameters>()
                    }
                    mapByParent["MainModel"]!![rv.name] = rs.parameters
                } else {
                    // the parent has a random variable and it is parameterized
                    if (!mapByParent.containsKey(pn)){
                        mapByParent[pn] = mutableMapOf<String, RVParameters>()
                    }
                    // it must now be there
                    mapByParent[pn]!![rv.name] = rs.parameters
                }
            }
        }
        return mapByParent
    }

    /**
     * @return the extracted parameters
     */
    private fun extractParameters() : Pair<Map<String, RVParameters>, List<RVParameterData>> {
        val rvList: List<RandomVariable> = model.randomVariables()
        val rvDataList = mutableListOf<RVParameterData>()
        val rvMap = mutableMapOf<String, RVParameters>()
        for (rv in rvList) {
            //TODO is it possible to extract the name of the property to which
            // the random variable is assigned?
            val rs: RandomIfc = rv.initialRandomSource
            if (rs is ParameterizedRV) {
                rvMap[rv.name] = rs.parameters
                // Resolve the random variable's owning element (its parent in
                // the model tree) once per RV and decorate every parameter
                // datum produced for it with the matching hierarchy fields.
                //
                // Subtle semantic: `elementPath` for a control returns ancestors
                // *above the holding element*, excluding the Model.  For an RV,
                // the analogous "holding element" is the RV's parent (the
                // element that owns the RV), not the RV itself.  Computing
                // `elementPath(rv)` would treat the RV as the leaf and include
                // the owner in the path — wrong.  Compute the path of the owner
                // instead so RV and control hierarchy fields share the same
                // convention.  For a top-level RV (owner == Model) we emit a
                // null parent and an empty path; in practice randomVariables()
                // returns RVs whose parent is an addressable element, so
                // `owner == null` is defensive.
                val owner: ModelElement? = ModelElementHierarchy.parentElement(rv)
                val parentName: String? = owner?.name
                val parentId: Int? = owner?.id
                val parentType: String? = owner?.let { it::class.simpleName }
                val path: List<String> =
                    owner?.let { ModelElementHierarchy.elementPath(it) } ?: emptyList()
                val rawData = rs.parameters.extractParameterData(rv.id, rv.name)
                for (datum in rawData) {
                    rvDataList.add(
                        datum.copy(
                            parentElementName = parentName,
                            parentElementId = parentId,
                            parentElementType = parentType,
                            elementPath = path
                        )
                    )
                }
            }
        }
        // ignores any double[] parameters
        return Pair(rvMap, rvDataList)
    }

    /**
     * Converts double and integer parameters to a Map that holds a Map, with the
     * outer key being the random variable name and the inner map the parameter names
     * as keys and the parameter values as values.  Ignores any double array parameters
     * and converts any integer parameter values to double values. The resulting
     * map can be used for data transfer.
     *
     * @return the parameters as a map of maps
     */
    val parametersAsDoubles: Map<String, MutableMap<String, Double>>
        get() {
            val theMap = LinkedHashMap<String, MutableMap<String, Double>>()
            for ((rvName, parameters) in rvParameters) {
                if (!theMap.containsKey(rvName)) {
                    val innerMap: MutableMap<String, Double> = LinkedHashMap()
                    theMap[rvName] = innerMap
                }
                val innerMap = theMap[rvName]!!
                for (pName in parameters.doubleParameterNames) {
                    innerMap[pName] = parameters.doubleParameter(pName)
                }
                for (pName in parameters.integerParameterNames) {
                    val v: Int = parameters.integerParameter(pName)
                    innerMap[pName] = v.toDouble()
                }
                // ignore any double[] parameters
            }
            return theMap
        }

    /**
     *  Converts the results of the property parametersAsDoubles to a
     *  Json string. A parameter may be infinite, such as a bound of a metalog distribution. Values that are not
     *  finite are written as the bare words `Infinity`, `-Infinity` and `NaN`, which strict JSON does not allow.
     *  To read them back, use a `Json` whose `allowSpecialFloatingPointValues` is true.
     */
    fun parametersAsJson(): String {
        val format = Json {
            prettyPrint = true
            allowSpecialFloatingPointValues = true
        }
        return format.encodeToString(parametersAsDoubles)
    }

    /**
     *  Converts the results of the property flatParametersAsDoubles
     *  to a Json string
     */
    fun flatParametersAsJson() : String {
        return flatParametersAsDoubles.toJson()
    }

    /**
     * Uses parametersAsDoubles to get a map of map, then flattens the map
     * to a single map with the key as the concatenated key of the outer and inner keys
     * concatenated with the current value of the rvParamConCatString character string,
     * which is "." by default.
     *
     * The combined key needs to be unique and not be present within the random variable names.
     *
     * @return the flattened map
     */
    val flatParametersAsDoubles: Map<String, Double>
        get() = flatParametersAsDoubles(rvParamConCatChar)

    /**
     * Uses parametersAsDoubles to get a map of map, then flattens the map
     * to a single map with the key as the concatenated key of the outer and inner keys
     * concatenated with the supplied character string. The combined key needs to be unique
     * and not be present within the random variable names.
     *
     * @param conCatString the char to form the common key
     * @return the flattened map
     */
    fun flatParametersAsDoubles(conCatString: Char): Map<String, Double> {
        return KSLMaps.flattenMap(parametersAsDoubles, conCatString.toString())
    }

    /**
     * A convenience method that will set any Double or Integer parameter to the
     * supplied double value provided that the named random variable is
     * available to be set, and it has the named parameter.
     *
     * The inner map represents the parameters to change.
     * Double values are coerced to Integer values
     * by rounding up. If the key of the supplied map representing the
     * random variable to change is not found, then no change occurs.
     * If the parameter name is not found for the named random variable's parameters
     * then no change occurs.  In other words, an unknown name is ignored. A value aimed
     * at a double-array parameter is a wrong kind, not an unknown name, and is refused.
     *
     * @param settings the map of settings
     * @throws IllegalArgumentException if a value is aimed at a double-array parameter; see [parameterKind]
     */
    fun changeParameters(settings: Map<String, Map<String, Double>>) {
        for ((rvName) in settings) {
            if (rvParameters.containsKey(rvName)) {
                for ((paramName, value) in settings[rvName]!!) {
                    changeParameter(rvName, paramName, value)
                }
            }
        }
    }

    /**
     * A convenience method to change the named parameter of the named random variable
     * to the supplied value. This will work with either double or integer parameters.
     * Integer parameters are coerced to the rounded up value of the supplied double,
     * provided that the integer can hold the supplied value.  If the named
     * random variable is not in the setter, then no value will change. If the named
     * parameter is not associated with the random variable type, then no change occurs.
     * In other words, the action fails, silently by returning false. A double-array
     * parameter cannot take a single value, and is refused; [parameterKind] tells the kinds apart.
     *
     * @param rvName    the name of the random variable to change, must not be null
     * @param paramName the parameter name of the random variable, must not be null
     * @param value     the value to change to
     * @return true if the value was changed, false if no change occurred
     * @throws IllegalArgumentException if the parameter is a double-array parameter
     */
    fun changeParameter(rvName: String, paramName: String, value: Double): Boolean {
        if (!rvParameters.containsKey(rvName)) {
            return false
        }
        require(parameterKind(rvName, paramName) != ModelInputKind.DOUBLE_ARRAY_PARAMETER) {
            "The parameter $paramName of random variable $rvName is an array of values and cannot be set to the single value $value"
        }
        val parameters: RVParameters? = rvParameters[rvName]
        return if (!parameters!!.containsParameter(paramName)) {
            false
        } else parameters.changeParameter(paramName, value)
        // ask the parameter to make the change
    }

    /**
     * The kind of the named parameter: [ModelInputKind.DOUBLE_PARAMETER], [ModelInputKind.INTEGER_PARAMETER] or
     * [ModelInputKind.DOUBLE_ARRAY_PARAMETER]; null when the random variable or the parameter does not exist.
     * A single value can be given to a parameter of the first two kinds only.
     *
     * @param rvName the name of the random variable
     * @param paramName the name of its parameter
     */
    fun parameterKind(rvName: String, paramName: String): ModelInputKind? {
        val parameters = rvParameters[rvName] ?: return null
        return when {
            paramName in parameters.doubleParameterNames -> ModelInputKind.DOUBLE_PARAMETER
            paramName in parameters.integerParameterNames -> ModelInputKind.INTEGER_PARAMETER
            paramName in parameters.doubleArrayParameterNames -> ModelInputKind.DOUBLE_ARRAY_PARAMETER
            else -> null
        }
    }

    /**
     * Why each random variable whose parameters are staged here cannot be built from them, by random-variable name;
     * empty when every one can. A run started with a value listed here throws when the variable is built.
     */
    fun validationMessages(): Map<String, String> {
        val messages = linkedMapOf<String, String>()
        for ((name, parameters) in rvParameters) {
            parameters.validationMessage()?.let { messages[name] = it }
        }
        return messages
    }

    /**
     * A convenience method to check if the named random variable exists and
     * if so, if the named paramName exists for it parameters
     *
     * @param rvName    the name of the random variable to change, must not be null
     * @param paramName the parameter name of the random variable, must not be null
     * @return true if the named random variable has a parameter with the provided name
     * False if the name random variable does not exist or the parameter name doesn't exit for it.
     */
    fun containsParameter(rvName: String, paramName: String) : Boolean{
        if (!rvParameters.containsKey(rvName)) {
            return false
        }
        return rvParameters[rvName]!!.containsParameter(paramName)
    }

//    /**
//     * The returned map cannot be modified, but the values can be retrieved and changed
//     * as needed. Changing the values have no effect within the model until they are applied.
//     *
//     * @return parameters for every parameterized random variable within the model
//     */
//    val allRVParameters: Map<String, RVParameters>
//        get() = rvParameters

    /**
     * Gets a parameters instance for the named random variable. This will be the current parameter settings being
     * used in the model.  This instance can be changed and then applied to the model.
     *
     * @param rvName the name of the random variable from the model, must not be null and must be in the model
     * @return the parameters associated with the named random variable
     */
    fun rvParameters(rvName: String): RVParameters {
        require(rvParameters.containsKey(rvName)) { "The supplied name is not a valid random variable name" }
        return rvParameters[rvName]!!
    }

    /**
     * @return the list of names for the random variables that are parameterized
     */
    val randomVariableNames: List<String>
        get() = ArrayList(rvParameters.keys)

    /**
     * @return the number of parameterized random variables that can be changed
     */
    val numberOfParameterizedRandomVariables: Int
        get() = rvParameters.size

    /**
     *  The names of the random variables that have a change staged through this setter and whose source was
     *  also replaced by hand since the setter last applied to them (or since it was made). Applying would
     *  drop one of the two, so [applyParameterChanges] refuses while this list is not empty.
     *
     *  @param model the model this setter was made from
     */
    fun conflictingRandomVariables(model: Model): List<String> {
        return model.randomVariables().filter { rv ->
            val staged = rvParameters[rv.name] ?: return@filter false
            val base = myBaseline[rv.name] ?: return@filter false
            staged != base && (rv.initialRandomSource as? ParameterizedRV)?.parameters != base
        }.map { it.name }
    }

    /**
     *  True if [applyParameterChanges] can apply: no random variable has both a staged change and a source
     *  set by hand (see [conflictingRandomVariables]).
     *
     *  @param model the model this setter was made from
     */
    fun canApplyParameterChanges(model: Model): Boolean = conflictingRandomVariables(model).isEmpty()

    /** Applies the changes staged through this setter to the model: each random variable whose parameters
     *  were changed through the setter gets a new source with those parameters, on the same random number
     *  stream. A random variable with nothing staged is left as it is, so a source set by hand, directly on
     *  the random variable, is kept.
     *
     *  The model calls this at the start of every run when it has a setter (once its `rvParameterSetter`
     *  property has been read), so a staged change applies to the run. Changing a random variable both
     *  through the setter and by hand is an error; check with [canApplyParameterChanges].
     *  Changing the parameters during the execution of a model is highly discouraged.
     *
     * @param model the model this setter was made from
     * @return the number of parameterized random variables that had their parameters changed in some way
     */
    fun applyParameterChanges(model: Model): Int {
        require(modelName == model.name) {
            "Cannot apply parameters from model, " + model.name +
                    ", to model " + modelName
        }
        require(modelId == model.id) {
            "Cannot apply parameters from model id =, " + model.id +
                    ", to model with id = " + modelId
        }
        val conflicts = conflictingRandomVariables(model)
        require(conflicts.isEmpty()) {
            "The random variables $conflicts of model $modelName have a parameter change staged through the parameter setter " +
                    "and a source set by hand since; change each one way only"
        }
        if (model.isRunning) {
            Model.logger.warn { "The model was running when attempting to apply parameter changes" }
        }
        var countChanged = 0
        for (rv in model.randomVariables()) {
            val staged: RVParameters = rvParameters[rv.name] ?: continue
            val base: RVParameters = myBaseline[rv.name] ?: continue
            if (staged != base) {
                countChanged++
                rv.initialRandomSource = staged.createRVariable(rv.streamNumber)
                (rv.initialRandomSource as? ParameterizedRV)?.parameters?.let { myBaseline[rv.name] = it }
            }
        }
        Model.logger.info{ "$countChanged out of $numberOfParameterizedRandomVariables random variable parameters were changed in the model via the parameter setter."}
        return countChanged
    }

    companion object {
        /**
         * The string used to flatten or un-flatten random variable parameters
         * Assumed as "." by default
         */
 //       var rvParamConCatString = "_PARAM_"
        var rvParamConCatChar: Char = '.'

        /**
         *  Splits the key into two strings based on the [catChar] regular expression. Since the
         *  flattened map of random variable parameters has a key that concatenates
         *  the name of the random variable with the parameter's name, this function
         *  can be used to separate them. The default concatenation string is held
         *  in rvParamConCatString, which is "." by default.
         */
        fun splitFlattenedRVKey(key: String, catChar: Char = rvParamConCatChar): Array<String> {
            return key.split(catChar, limit = 2).toTypedArray()
        }

    }
}