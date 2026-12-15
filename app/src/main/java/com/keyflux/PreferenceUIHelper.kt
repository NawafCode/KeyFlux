package com.keyflux

import android.content.Context
import android.util.AttributeSet
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Method

// Reflection layer over the preference library.
//
// Gboard ships androidx.preference through R8: class names survive, method and
// field names do not (5.9.50 keeps `Preference` but `getKey` is gone and the key
// lives in a one-letter field). Every accessor tries the real name first, then a
// signature scan, and verifies before accepting the result.
internal class PreferenceUIHelper(private val plugin: PluginEntry) {

    private fun log(msg: String) = plugin.log(msg)

    @Volatile
    private var indexGetter: Method? = null

    @Volatile
    private var keyField: java.lang.reflect.Field? = null

    @Volatile
    private var keyGetter: Method? = null

    @Volatile
    private var keySetter: String? = null

    @Volatile
    private var keysResolved = false

    @Volatile
    private var titleMethod: Method? = null

    @Volatile
    private var summaryMethod: Method? = null

    @Volatile
    private var titleFieldName: String? = null

    @Volatile
    private var summaryFieldName: String? = null

    @Volatile
    private var textRolesResolved = false

    @Volatile
    private var changeField: java.lang.reflect.Field? = null

    @Volatile
    private var clickField: java.lang.reflect.Field? = null

    @Volatile
    private var listenersResolved = false

    @Volatile
    private var persistentField: java.lang.reflect.Field? = null

    @Volatile
    private var enabledSetter: Method? = null

    @Volatile
    private var enabledField: java.lang.reflect.Field? = null

    @Volatile
    private var boolRolesResolved = false

    private companion object {
        const val MAX_CHILDREN = 512

        val SKIP_GETTERS = setOf(
            "getActivity", "getContext", "getView", "getResources", "getArguments",
            "getLayoutInflater", "getFragmentManager", "getChildFragmentManager",
            "getParentFragment", "getParentFragmentManager", "getLifecycle",
            "getViewModelStore", "getSavedStateRegistry", "getActivityResultRegistry",
            "getDefaultViewModelCreationExtras", "getHost", "getTag", "getClass",
            "hashCode", "toString", "getReenterTransition", "getEnterTransition",
            "getExitTransition", "getReturnTransition", "getSharedElementEnterTransition",
            "getSharedElementReturnTransition", "getPostponedEnterTransition",
            "requireActivity", "requireContext", "requireHost", "requireFragmentManager",
            "requireParentFragment"
        )

        val SKIP_BOOL_SETTERS = setOf(
            "setvisible", "setenabled", "setselectable", "setpersistent",
            "setsinglelinetitle", "seticonspacereserved", "setshoulddisableview",
            "setrecycleenabled", "setcopyingenabled", "setallowdividerabove",
            "setallowdividerbelow", "setdividerallowedabove", "setdividerallowedbelow",
            "setwasdetached", "setrequirekey", "setsummaryon", "setdependent"
        )

        val KEY_SHAPE = Regex("^[a-z0-9_]+$")

        fun isVoid(method: Method) = method.returnType == Void.TYPE

        // setKey returns the preference on newer builds, so any return type
        fun isStringSetter(method: Method) =
            method.parameterTypes.size == 1 && method.parameterTypes[0] == String::class.java

        fun isTextSetter(method: Method) =
            method.parameterTypes.size == 1 &&
                method.parameterTypes[0] == CharSequence::class.java && isVoid(method)

        fun isBoolSetter(method: Method) =
            method.parameterTypes.size == 1 &&
                method.parameterTypes[0] == Boolean::class.javaPrimitiveType && isVoid(method)

        fun isInterfaceSetter(method: Method) =
            method.parameterTypes.size == 1 && method.parameterTypes[0].isInterface && isVoid(method)
    }

    // --- reflection helpers ---

    private fun findMethod(target: Any, name: String?, test: (Method) -> Boolean): Method? {
        var clazz: Class<*>? = target.javaClass
        while (clazz != null && clazz != Any::class.java) {
            for (method in clazz.declaredMethods) {
                if ((name == null || method.name == name) && test(method)) return method
            }
            clazz = clazz.superclass
        }
        return null
    }

    private fun fire(target: Any, method: Method, vararg args: Any?): Any? {
        method.isAccessible = true
        return method.invoke(target, *args)
    }

    private fun settersOf(target: Any, test: (Method) -> Boolean): List<Method> {
        val out = ArrayList<Method>()
        var clazz: Class<*>? = target.javaClass
        while (clazz != null && clazz != Any::class.java) {
            for (method in clazz.declaredMethods) if (test(method)) out.add(method)
            clazz = clazz.superclass
        }
        return out
    }

    // Calls the real API, else writes the backing field, else probes setters.
    // `verify` reads the value back and only keeps a setter that took it.
    private fun write(
        pref: Any,
        api: String,
        field: String?,
        value: Any,
        accept: (Method) -> Boolean,
        verify: Boolean = false,
        preferred: String? = null,
        skip: String? = null,
        rank: String? = null,
        verifyWith: ((Any) -> String?)? = null
    ): Boolean {
        try {
            XposedHelpers.callMethod(pref, api, value)
            return true
        } catch (t: Throwable) {
            // probe below
        }

        if (field != null) {
            try {
                XposedHelpers.setObjectField(pref, field, value)
                return true
            } catch (t: Throwable) {
                // probe below
            }
        }

        val candidates = settersOf(pref, accept).filter { it.name != skip }
        val ordered = candidates.sortedBy { method ->
            when {
                method.name == preferred -> 0
                rank != null && method.name.lowercase().contains(rank) -> 1
                else -> 2
            }
        }

        for (method in ordered) {
            try {
                fire(pref, method, value)
            } catch (e: Throwable) {
                // a failed candidate may still have touched state
                try {
                    fire(pref, method, null as String?)
                } catch (e2: Throwable) {
                    // nothing happened
                }
                continue
            }

            val readBack = verifyWith?.invoke(pref) ?: getPreferenceKey(pref)
            if (!verify || readBack == value) {
                log("$api via ${method.name}")
                return true
            }
            // A candidate that changed nothing observable can be undone safely;
            // one that wrote something else is left alone.
            if (readBack != null) continue
            try {
                fire(pref, method, null as String?)
            } catch (e: Throwable) {
                // keep looking
            }
        }
        return false
    }

    // R8 can strip the 1-arg Preference(Context) constructor while keeping the
    // XML-inflation (Context, AttributeSet) overloads.
    fun newPreference(clazz: Class<*>, context: Context): Any {
        val attempts: List<Pair<Array<Class<*>>, Array<Any?>>> = listOf(
            arrayOf<Class<*>>(Context::class.java) to arrayOf<Any?>(context),
            arrayOf<Class<*>>(Context::class.java, AttributeSet::class.java) to arrayOf<Any?>(context, null),
            arrayOf<Class<*>>(Context::class.java, AttributeSet::class.java, Int::class.javaPrimitiveType!!) to
                arrayOf<Any?>(context, null, 0),
            arrayOf<Class<*>>(
                Context::class.java, AttributeSet::class.java,
                Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!
            ) to arrayOf<Any?>(context, null, 0, 0)
        )
        var lastError: Throwable? = null
        for ((types, args) in attempts) {
            try {
                val ctor = clazz.getDeclaredConstructor(*types)
                ctor.isAccessible = true
                return ctor.newInstance(*args)
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: NoSuchMethodException("${clazz.name}(Context)")
    }

    // --- screen and context ---

    fun getPreferenceScreen(fragment: Any, classLoader: ClassLoader): Any? {
        try {
            XposedHelpers.callMethod(fragment, "getPreferenceScreen")?.let { return it }
        } catch (t: Throwable) {
            // scan below
        }

        val group = try {
            XposedHelpers.findClass("androidx.preference.PreferenceGroup", classLoader)
        } catch (t: Throwable) {
            null
        }

        val candidates = ArrayList<Pair<Method, Int>>()
        var clazz: Class<*>? = fragment.javaClass
        while (clazz != null && clazz != Any::class.java) {
            for (method in clazz.declaredMethods) {
                if (method.parameterTypes.isNotEmpty() || method.returnType.isPrimitive) continue
                if (method.returnType == String::class.java || method.returnType == Context::class.java) continue
                if (method.name in SKIP_GETTERS) continue
                val name = method.name.lowercase()
                val rank = if (name.contains("preference") || name.contains("screen") || name.contains("group")) 0 else 1
                candidates.add(method to rank)
            }
            clazz = clazz.superclass
        }

        for ((method, _) in candidates.sortedBy { it.second }) {
            val result = try {
                fire(fragment, method)
            } catch (t: Throwable) {
                null
            } ?: continue

            val looksRight = group?.isInstance(result) == true ||
                result.javaClass.name.lowercase().let { it.contains("preferencescreen") || it.contains("preferencegroup") }
            if (looksRight) return result
        }
        log("preference screen not resolved")
        return null
    }

    fun getFragmentContext(fragment: Any): Context? {
        try {
            (XposedHelpers.callMethod(fragment, "getContext") as? Context)?.let { return it }
        } catch (t: Throwable) {
            // scan below
        }

        findMethod(fragment, null) { it.parameterTypes.isEmpty() && it.returnType == Context::class.java }
            ?.let { method ->
                val context = try {
                    fire(fragment, method) as? Context
                } catch (t: Throwable) {
                    null
                }
                if (context != null) return context
            }

        // getContext() on the platform fragment is API 23
        if (fragment is android.app.Fragment) return fragment.activity
        log("fragment context not resolved")
        return null
    }

    // --- groups ---

    private fun isPreference(obj: Any): Boolean {
        var clazz: Class<*>? = obj.javaClass
        while (clazz != null) {
            val name = clazz.name
            if (name == "androidx.preference.Preference" ||
                name == "android.preference.Preference" ||
                name == "android.support.v7.preference.Preference"
            ) return true
            clazz = clazz.superclass
        }
        return false
    }

    internal fun isPreferenceGroup(obj: Any): Boolean {
        var clazz: Class<*>? = obj.javaClass
        while (clazz != null) {
            val name = clazz.name
            if (name == "androidx.preference.PreferenceGroup" ||
                name == "android.preference.PreferenceGroup" ||
                name == "android.support.v7.preference.PreferenceGroup"
            ) return true
            clazz = clazz.superclass
        }
        return false
    }

    // The child list lives in PreferenceGroup on 5.9.50 while the group's own
    // class only carries an obfuscated child array, so it is picked from that
    // exact class and validated against the live screen.
    fun resolveChildrenField(screen: Any) {
        if (childField != null) return
        var clazz: Class<*>? = screen.javaClass
        while (clazz != null && clazz != Any::class.java) {
            if (clazz.simpleName == "PreferenceGroup") {
                for (field in clazz.declaredFields) {
                    if (!List::class.java.isAssignableFrom(field.type)) continue
                    field.isAccessible = true
                    val items = try {
                        (field.get(screen) as? List<*>)?.filterNotNull()
                    } catch (t: Throwable) {
                        null
                    } ?: continue
                    if (items.all(::isPreference)) {
                        childField = field
                        log("children field = ${clazz.name}#${field.name}")
                        return
                    }
                }
            }
            clazz = clazz.superclass
        }
        log("children field not resolved")
    }

    // Main-screen header rows: the setKey(String) overload on this build
    // resolves to the one that writes a boolean, so the key field never gets the
    // value from the normal setter. Scan String fields on live rows instead and
    // keep the one that carries row keys: settings_header_* on the real screen,
    // keyflux_* after injection, both are key-shaped.
    @Volatile
    private var headerKeyField: java.lang.reflect.Field? = null

    // Section ids are gone from Resources on some devices, and with them the
    // header values; the row list is enough either way.
    fun headerKeys(screen: Any): List<String> {
        val out = ArrayList<String>()
        for (i in 0 until getPreferenceCount(screen)) {
            val row = getPreference(screen, i) ?: continue
            headerKey(row)?.let { out.add(it) }
            for (j in 0 until getPreferenceCount(row)) {
                getPreference(row, j)?.let { child -> headerKey(child)?.let { out.add(it) } }
            }
        }
        return out
    }

    private fun headerRows(screen: Any): List<Any> {
        val out = ArrayList<Any>()
        for (i in 0 until getPreferenceCount(screen)) {
            val row = getPreference(screen, i) ?: continue
            if (getPreferenceCount(row) == 0) out.add(row)
            else for (j in 0 until getPreferenceCount(row)) getPreference(row, j)?.let { out.add(it) }
        }
        return out
    }

    // Samples the rows the screen actually has: on a fresh screen they exist
    // even when the group they live in is filled later, and the first row's class
    // is the HeaderPreference, not the enclosing group.
    fun resolveHeaderKeyField(screen: Any) {
        if (headerKeyField != null) return
        val samples = headerRows(screen)
        if (samples.isEmpty()) {
            log("header key: no rows to sample")
            return
        }
        var best: java.lang.reflect.Field? = null
        var hits = 0
        var clazz: Class<*>? = samples.first().javaClass
        while (clazz != null && clazz != Any::class.java) {
            for (field in clazz.declaredFields) {
                if (field.type != String::class.java) continue
                field.isAccessible = true
                var fieldHits = 0
                for (row in samples) {
                    val value = try {
                        field.get(row) as? String
                    } catch (t: Throwable) {
                        null
                    }
                    if (value != null && (value.startsWith("settings_header_") || value.startsWith("keyflux_"))) {
                        fieldHits++
                    }
                }
                if (fieldHits > hits) {
                    best = field
                    hits = fieldHits
                }
            }
            clazz = clazz.superclass
        }
        if (best == null) {
            log("header key field not resolved")
            return
        }
        headerKeyField = best
        log("header key field = ${best.name} ($hits/${samples.size} rows)")
    }

    fun setRowKey(pref: Any, key: String) {
        val field = headerKeyField
        if (field != null) {
            try {
                field.set(pref, key)
                return
            } catch (t: Throwable) {
                log("row key field write failed: ${t.message}")
            }
        }
        if (!write(pref, "setKey", null, key, ::isStringSetter, verify = true, preferred = keySetter,
                verifyWith = { row -> headerKey(row) })) {
            log("setRowKey failed for $key")
        }
    }

    val rowKeyFieldName: String? get() = headerKeyField?.name

    // Header resource name of a row, or null when this row has no header key.
    fun headerKey(pref: Any): String? {
        val field = headerKeyField
        if (field != null) {
            val v = try {
                (field.get(pref) as? String)?.takeIf { it.isNotEmpty() }
            } catch (t: Throwable) {
                null
            }
            if (v != null) return v
        }
        // Unobfuscated androidx builds expose getKey directly.
        return try {
            (XposedHelpers.callMethod(pref, "getKey") as? String)?.takeIf { it.isNotEmpty() }
        } catch (t: Throwable) {
            null
        }
    }

    @Volatile
    private var childField: java.lang.reflect.Field? = null

    private fun childList(group: Any): List<Any>? {
        val field = childField ?: return null
        return try {
            (field.get(group) as? List<*>)?.filterNotNull()
        } catch (t: Throwable) {
            null
        }
    }

    fun getPreferenceCount(group: Any): Int {
        if (!isPreferenceGroup(group)) return 0
        childList(group)?.let { return it.size }

        try {
            return XposedHelpers.callMethod(group, "getPreferenceCount") as Int
        } catch (t: Throwable) {
            // count below
        }

        var count = 0
        while (count < MAX_CHILDREN && getPreference(group, count) != null) count++
        return count
    }

    fun getPreference(group: Any, index: Int): Any? {
        if (!isPreferenceGroup(group)) return null
        childList(group)?.let { items ->
            if (index in items.indices) return items[index]
        }

        try {
            return XposedHelpers.callMethod(group, "getPreference", index)
        } catch (t: Throwable) {
            // probe below
        }

        indexGetter?.takeIf { it.declaringClass.isAssignableFrom(group.javaClass) }?.let { cached ->
            try {
                fire(group, cached, index)?.takeIf(::isPreference)?.let { return it }
            } catch (t: Throwable) {
                // rescan
            }
        }

        // Only accept methods whose return type is not a JDK String/CharSequence,
        // and verify the returned object is actually a Preference so a random
        // (int)->Object helper can never be cached or recursed into.
        val method = findMethod(group, null) {
            it.parameterTypes.size == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                !it.returnType.isPrimitive && it.returnType != Void.TYPE &&
                !CharSequence::class.java.isAssignableFrom(it.returnType)
        } ?: return null

        val value = try {
            fire(group, method, index)
        } catch (t: Throwable) {
            null
        } ?: return null

        if (!isPreference(value)) return null
        indexGetter = method
        return value
    }

    fun findPreference(group: Any, key: String): Any? {
        try {
            XposedHelpers.callMethod(group, "findPreference", key)?.let { return it }
        } catch (t: Throwable) {
            // walk below
        }
        val found = walkForKey(group, key)
        if (found == null) log("preference '$key' not found")
        return found
    }

    private fun walkForKey(group: Any, key: String): Any? {
        for (i in 0 until getPreferenceCount(group)) {
            val child = getPreference(group, i) ?: continue
            if (getPreferenceKey(child) == key) return child
            if (getPreferenceCount(child) > 0) walkForKey(child, key)?.let { return it }
        }
        return null
    }

    // addPreference is void on 5.9.50 and shares its shape with
    // removePreference, so only a child count increase is accepted
    fun addPreference(group: Any, preference: Any): Boolean {
        try {
            val result = XposedHelpers.callMethod(group, "addPreference", preference)
            return result != false
        } catch (t: Throwable) {
            // scan below
        }

        for (method in settersOf(group) {
            it.parameterTypes.size == 1 && !it.parameterTypes[0].isPrimitive && isVoid(it)
        }) {
            val before = getPreferenceCount(group)
            try {
                fire(group, method, preference)
            } catch (e: Throwable) {
                continue
            }
            if (getPreferenceCount(group) > before) {
                log("add via ${method.name}")
                return true
            }
        }
        log("addPreference failed")
        return false
    }

    // --- preference properties ---

    // Every String field on the preference and its parents, for the on-device
    // dump. Read-only, used only when the log switch is on.
    fun stringFields(obj: Any): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        var clazz: Class<*>? = obj.javaClass
        while (clazz != null && clazz != Any::class.java) {
            for (field in clazz.declaredFields) {
                if (field.type != String::class.java) continue
                try {
                    field.isAccessible = true
                    (field.get(obj) as? String)?.let { out.add(field.name to it) }
                } catch (t: Throwable) {
                    // closed field
                }
            }
            clazz = clazz.superclass
        }
        return out
    }

    fun getPreferenceKey(pref: Any): String? {
        try {
            (XposedHelpers.callMethod(pref, "getKey") as? String)?.let { return it }
        } catch (t: Throwable) {
            // probe below
        }

        // Resolved row key first. On 18.8.3 one setKey overload writes a
        // boolean, so the guessed accessor below returns null for every row.
        headerKey(pref)?.let { return it }

        // build 5.9.50 has no getKey at all, only the field; without it anchors
        // and the already-injected check read nothing
        keyField?.let { field ->
            val value = try {
                field.get(pref) as? String
            } catch (t: Throwable) {
                null
            }
            if (looksLikeKey(value)) return value
        }

        keyGetter?.let { getter ->
            val value = try {
                getter.invoke(pref) as? String
            } catch (t: Throwable) {
                null
            }
            if (looksLikeKey(value)) return value
        }

        val method = findMethod(pref, null) {
            it.parameterTypes.isEmpty() && it.returnType == String::class.java &&
                it.name != "toString" && it.name != "hashCode" && it.name != "equals"
        } ?: return null

        val value = try {
            fire(pref, method) as? String
        } catch (t: Throwable) {
            null
        }
        if (looksLikeKey(value)) return value
        return null
    }

    fun setPreferenceKey(pref: Any, key: String) {
        setRowKey(pref, key)
        if (getPreferenceKey(pref) == key) return
        log("setPreferenceKey not verified for $key")
    }

    // setTitle and setSummary share one CharSequence signature and subclasses
    // (TwoStatePreference) add colliding single-letter methods like setSummaryOff.
    // Holding the resolved Method from Preference itself avoids hitting them.
    private fun textStuck(pref: Any, text: CharSequence, fieldName: String?): Boolean =
        textFields(pref).any { (name, field) ->
            if (fieldName != null && name != fieldName) return@any false
            try {
                field.get(pref)?.toString() == text.toString()
            } catch (t: Throwable) {
                false
            }
        }

    private fun writeText(
        pref: Any,
        api: String,
        fallbackField: String,
        text: CharSequence,
        resolved: Method?,
        fieldName: String?,
        avoid: Method?
    ): Boolean {
        if (resolved != null) {
            try {
                fire(pref, resolved, text)
                if (textStuck(pref, text, fieldName)) return true
            } catch (t: Throwable) {
                // fall through to API / probe
            }
        }

        try {
            XposedHelpers.callMethod(pref, api, text)
            if (textStuck(pref, text, fieldName)) return true
        } catch (t: Throwable) {
            // probe below
        }

        try {
            XposedHelpers.setObjectField(pref, fallbackField, text)
            if (textStuck(pref, text, fieldName)) return true
        } catch (t: Throwable) {
            // probe below
        }

        val candidates = settersOf(pref, ::isTextSetter).filter { it != avoid }
        for (method in candidates) {
            try {
                fire(pref, method, text)
            } catch (e: Throwable) {
                continue
            }
            if (textStuck(pref, text, fieldName)) {
                log("$api via ${method.declaringClass.simpleName}#${method.name}")
                return true
            }
        }
        log("$api not confirmed")
        return false
    }

    fun setPreferenceTitle(pref: Any, title: CharSequence) {
        writeText(pref, "setTitle", "mTitle", title, titleMethod, titleFieldName, summaryMethod)
    }

    fun setPreferenceSummary(pref: Any, summary: CharSequence) {
        writeText(pref, "setSummary", "mSummary", summary, summaryMethod, summaryFieldName, titleMethod)
    }

    fun setPreferenceChecked(pref: Any, checked: Boolean) {
        try {
            XposedHelpers.callMethod(pref, "setChecked", checked)
            return
        } catch (t: Throwable) {
            // probe TwoStatePreference subclass setters only (never Preference itself)
        }
        var clazz: Class<*>? = pref.javaClass
        val candidates = ArrayList<Method>()
        while (clazz != null && clazz != Any::class.java &&
            clazz.name != "androidx.preference.Preference" &&
            clazz.name != "android.preference.Preference" &&
            clazz.name != "android.support.v7.preference.Preference"
        ) {
            for (method in clazz.declaredMethods) {
                if (isBoolSetter(method) && method.name.lowercase() !in SKIP_BOOL_SETTERS) {
                    candidates.add(method)
                }
            }
            clazz = clazz.superclass
        }
        val ordered = candidates.sortedByDescending { it.name.lowercase().contains("checked") }
        for (method in ordered) {
            try {
                fire(pref, method, checked)
                log("setChecked via ${method.name}")
                return
            } catch (t: Throwable) {
                // try next
            }
        }
        log("setChecked failed")
    }

    fun setPreferenceEnabled(pref: Any, enabled: Boolean) {
        enabledSetter?.let { setter ->
            try {
                fire(pref, setter, enabled)
                return
            } catch (t: Throwable) {
                // fall through
            }
        }
        try {
            XposedHelpers.callMethod(pref, "setEnabled", enabled)
            return
        } catch (t: Throwable) {
            // try resolved field
        }
        enabledField?.let { field ->
            try {
                field.setBoolean(pref, enabled)
                return
            } catch (t: Throwable) {
                // fall through
            }
        }
        log("setPreferenceEnabled failed")
    }

    // R8 often strips setPersistent(boolean) completely because Gboard only sets
    // android:persistent from XML; write the resolved mPersistent field directly.
    fun setPreferencePersistent(pref: Any, persistent: Boolean) {
        try {
            XposedHelpers.callMethod(pref, "setPersistent", persistent)
            return
        } catch (t: Throwable) {
            // fall through to backing field
        }
        persistentField?.let { field ->
            try {
                field.setBoolean(pref, persistent)
                return
            } catch (t: Throwable) {
                // fall through
            }
        }
        try {
            XposedHelpers.setBooleanField(pref, "mPersistent", persistent)
            return
        } catch (t: Throwable) {
            log("setPreferencePersistent failed")
        }
    }

    // --- discovery ---

    private fun looksLikeKey(value: String?): Boolean =
        !value.isNullOrEmpty() && value.length <= 80 && KEY_SHAPE.matches(value)

    private fun methodsOf(clazz: Class<*>, returnType: Class<*>): List<Method> {
        val out = ArrayList<Method>()
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            for (method in current.declaredMethods) {
                if (method.parameterTypes.isEmpty() && method.returnType == returnType) out.add(method)
            }
            current = current.superclass
        }
        return out
    }

    // Scores every string field and getter on real preferences: the one holding
    // key-shaped values is the key. The setter is then the one that getter reads
    // back on a throwaway instance.
    fun resolveKeyAccessors(screen: Any, preferenceClass: Class<*>, context: Context) {
        if (keysResolved) return
        try {
            val samples = ArrayList<Any>()
            val seen = HashSet<Any>()

            fun collect(group: Any, depth: Int) {
                if (depth > 3 || samples.size >= 40) return
                for (i in 0 until getPreferenceCount(group)) {
                    val child = getPreference(group, i) ?: continue
                    if (!seen.add(child)) continue
                    samples.add(child)
                    if (samples.size >= 40) return
                    collect(child, depth + 1)
                }
            }
            collect(screen, 0)
            if (samples.isEmpty()) {
                log("key accessors: no samples")
                return
            }

            var bestField: java.lang.reflect.Field? = null
            var fieldHits = 0
            var clazz: Class<*>? = preferenceClass
            while (clazz != null && clazz != Any::class.java) {
                for (field in clazz.declaredFields) {
                    if (field.type != String::class.java) continue
                    val hits = try {
                        field.isAccessible = true
                        samples.count { looksLikeKey(field.get(it) as? String) }
                    } catch (t: Throwable) {
                        0
                    }
                    if (hits > fieldHits) {
                        bestField = field
                        fieldHits = hits
                    }
                }
                clazz = clazz.superclass
            }

            var best: Method? = null
            var bestHits = 0
            for (method in methodsOf(preferenceClass, String::class.java)) {
                val hits = try {
                    method.isAccessible = true
                    samples.count { looksLikeKey(method.invoke(it) as? String) }
                } catch (t: Throwable) {
                    0
                }
                if (hits > bestHits) {
                    best = method
                    bestHits = hits
                }
            }

            if (bestField != null) {
                keyField = bestField
                log("key field = ${bestField.name} ($fieldHits hits)")
            }
            if (best != null) {
                keyGetter = best
                log("key getter = ${best.name} ($bestHits hits)")
            }
            // Without this the injected keyflux_* rows cannot be told apart from
            // Gboard's own rows and the whole settings screen looks uninjected.
            // Never overwrite an already-found headerKeyField with null.
            if (bestField != null) {
                headerKeyField = bestField
                log("row key field = ${bestField.name} ($fieldHits hits)")
            }

            val probe = try {
                newPreference(preferenceClass, context)
            } catch (t: Throwable) {
                null
            }
            if (probe != null && best != null) {
                val sentinel = "__keyflux_probe_key__"
                for (method in settersOf(probe, ::isStringSetter)) {
                    try {
                        fire(probe, method, sentinel)
                        if (best.invoke(probe) as? String == sentinel) {
                            keySetter = method.name
                            break
                        }
                    } catch (t: Throwable) {
                        // not the key setter
                    }
                    try {
                        fire(probe, method, null as String?)
                    } catch (t: Throwable) {
                        // ignore
                    }
                }
            }
            keysResolved = true
        } catch (t: Throwable) {
            log("resolveKeyAccessors failed: ${t.message}")
        }
    }

    private fun textFields(obj: Any): List<Pair<String, java.lang.reflect.Field>> {
        val out = ArrayList<Pair<String, java.lang.reflect.Field>>()
        var clazz: Class<*>? = obj.javaClass
        while (clazz != null && clazz != Any::class.java) {
            for (field in clazz.declaredFields) {
                if (field.type != CharSequence::class.java) continue
                try {
                    field.isAccessible = true
                    out.add(field.name to field)
                } catch (t: Throwable) {
                    // closed field
                }
            }
            clazz = clazz.superclass
        }
        return out
    }

    // Title and summary are told apart from live rows, then each CharSequence
    // setter is probed on a throwaway instance to see which field it writes.
    fun resolveTextRoles(screen: Any, preferenceClass: Class<*>, context: Context) {
        if (textRolesResolved) return
        try {
            var titleField: String? = null
            var summaryField: String? = null
            val seen = HashSet<Any>()

            fun walk(group: Any, depth: Int) {
                if (depth > 3 || (titleField != null && summaryField != null)) return
                for (i in 0 until getPreferenceCount(group)) {
                    val child = getPreference(group, i) ?: continue
                    if (!seen.add(child)) continue

                    val filled = textFields(child).mapNotNull { (name, field) ->
                        val value = field.get(child)
                        if (value is CharSequence && value.isNotEmpty()) name else null
                    }
                    if (titleField == null && filled.size == 1) titleField = filled[0]
                    if (titleField != null && summaryField == null && filled.size >= 2 && titleField in filled) {
                        summaryField = filled.first { it != titleField }
                    }
                    walk(child, depth + 1)
                }
            }
            walk(screen, 0)

            if (titleField == null) {
                log("text roles: title field unknown")
                return
            }

            val probe = try {
                newPreference(preferenceClass, context)
            } catch (t: Throwable) {
                log("text roles: probe failed: ${t.message}")
                return
            }

            val byField = LinkedHashMap<String, Method>()
            settersOf(probe, ::isTextSetter).forEachIndexed { index, method ->
                val sentinel = "__KEYFLUX_PROBE_$index"
                try {
                    fire(probe, method, sentinel)
                } catch (t: Throwable) {
                    return@forEachIndexed
                }
                textFields(probe).firstOrNull { (_, field) ->
                    field.get(probe)?.toString() == sentinel
                }?.let { (name, _) -> byField[name] = method }
            }

            // Preference only has two CharSequence fields (title and summary);
            // when live rows have no summary populated yet during XML inflate,
            // the remaining probed setter on Preference itself is setSummary.
            if (summaryField == null) {
                summaryField = byField.keys.firstOrNull { it != titleField }
            }

            titleFieldName = titleField
            summaryFieldName = summaryField
            titleMethod = byField[titleField]
            summaryMethod = summaryField?.let { byField[it] }
            if (titleMethod != null) textRolesResolved = true
            log("text roles: title=${titleMethod?.name}($titleField) summary=${summaryMethod?.name}($summaryField)")
        } catch (t: Throwable) {
            log("resolveTextRoles failed: ${t.message}")
        }
    }

    // Resolves mPersistent and setEnabled/mEnabled on obfuscated Preference classes.
    // On R8 builds setPersistent is stripped and calling an arbitrary (Z)V setter hits
    // TwoStatePreference#setChecked or Preference#notifyDependencyChange instead.
    fun resolveBoolRoles(screen: Any, preferenceClass: Class<*>, context: Context) {
        if (boolRolesResolved) return
        try {
            val boolFields = preferenceClass.declaredFields
                .filter { it.type == Boolean::class.javaPrimitiveType }
                .onEach { it.isAccessible = true }
            val boolGetters = preferenceClass.declaredMethods
                .filter { it.parameterTypes.isEmpty() && it.returnType == Boolean::class.javaPrimitiveType }
                .onEach { it.isAccessible = true }
            val boolSetters = preferenceClass.declaredMethods
                .filter(::isBoolSetter)
                .onEach { it.isAccessible = true }

            val probe = try {
                newPreference(preferenceClass, context)
            } catch (t: Throwable) {
                null
            }

            if (probe != null) {
                setRowKey(probe, "__keyflux_bool_probe__")

                // isEnabled() = mEnabled && mDependencyMet && mParentDependencyMet:
                // the unique ()Z getter on Preference whose value turns false when
                // flipping any of 3 distinct true boolean fields.
                val isEnabledMethod = boolGetters.firstOrNull { it.name == "isEnabled" }
                    ?: boolGetters.firstOrNull { getter ->
                        val base = runCatching { getter.invoke(probe) as? Boolean }.getOrNull()
                        if (base != true) return@firstOrNull false
                        var triggers = 0
                        for (field in boolFields) {
                            if (!field.getBoolean(probe)) continue
                            try {
                                field.setBoolean(probe, false)
                                if (runCatching { getter.invoke(probe) as? Boolean }.getOrNull() == false) triggers++
                            } finally {
                                field.setBoolean(probe, true)
                            }
                        }
                        triggers >= 3
                    }

                val namedEnabled = boolSetters.firstOrNull { it.name == "setEnabled" }
                if (namedEnabled != null) {
                    enabledSetter = namedEnabled
                } else if (isEnabledMethod != null) {
                    val probe2 = runCatching { newPreference(preferenceClass, context) }.getOrNull()
                    if (probe2 != null) {
                        for (setter in boolSetters) {
                            val before = boolFields.associateWith { it.getBoolean(probe2) }
                            val turnedOff = try {
                                setter.invoke(probe2, false)
                                runCatching { isEnabledMethod.invoke(probe2) as? Boolean }.getOrNull() == false
                            } catch (t: Throwable) {
                                false
                            }
                            if (turnedOff) {
                                val changed = boolFields.firstOrNull { it.getBoolean(probe2) != before[it] }
                                val turnedBackOn = try {
                                    setter.invoke(probe2, true)
                                    runCatching { isEnabledMethod.invoke(probe2) as? Boolean }.getOrNull() == true
                                } catch (t: Throwable) {
                                    false
                                }
                                if (turnedBackOn) {
                                    enabledSetter = setter
                                    enabledField = changed
                                    break
                                }
                            }
                            for ((field, orig) in before) field.setBoolean(probe2, orig)
                        }
                    }
                }

                // shouldPersist() = mPreferenceManager != null && mPersistent && hasKey().
                // Header rows in Gboard's main screen declare android:persistent="false",
                // so copy the screen's PreferenceManager onto the fresh probe (where
                // mPersistent defaults to true) and see which getter/field tracks it.
                persistentField = boolFields.firstOrNull { it.name == "mPersistent" }
                if (persistentField == null) {
                    val attached = headerRows(screen).firstOrNull() ?: screen
                    val managerFields = preferenceClass.declaredFields
                        .filter { !it.type.isPrimitive && it.type != String::class.java &&
                            !CharSequence::class.java.isAssignableFrom(it.type) &&
                            !android.content.Context::class.java.isAssignableFrom(it.type) }
                        .onEach { it.isAccessible = true }
                    val baseBefore = boolGetters.associateWith { g ->
                        runCatching { g.invoke(probe) as? Boolean }.getOrNull()
                    }
                    for (refField in managerFields) {
                        val mgr = runCatching { refField.get(attached) }.getOrNull() ?: continue
                        if (runCatching { refField.get(probe) }.getOrNull() != null) continue
                        try {
                            refField.set(probe, mgr)
                            val shouldPersist = boolGetters.firstOrNull { it.name == "shouldPersist" }
                                ?: boolGetters.firstOrNull { g ->
                                    baseBefore[g] == false &&
                                        runCatching { g.invoke(probe) as? Boolean }.getOrNull() == true
                                }
                            if (shouldPersist != null) {
                                for (field in boolFields) {
                                    if (!field.getBoolean(probe)) continue
                                    val flips = try {
                                        field.setBoolean(probe, false)
                                        runCatching { shouldPersist.invoke(probe) as? Boolean }.getOrNull() == false
                                    } catch (t: Throwable) {
                                        false
                                    } finally {
                                        field.setBoolean(probe, true)
                                    }
                                    if (flips) {
                                        persistentField = field
                                        break
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            // not the manager field
                        } finally {
                            runCatching { refField.set(probe, null) }
                        }
                        if (persistentField != null) break
                    }
                }
            }

            if (persistentField != null || enabledSetter != null) boolRolesResolved = true
            log("bool roles: persistent=${persistentField?.name} enabled=${enabledSetter?.name}(${enabledField?.name})")
        } catch (t: Throwable) {
            log("resolveBoolRoles failed: ${t.message}")
        }
    }

    // --- listeners ---

    // The two listener fields hold interfaces with one boolean method each.
    // Click takes (Preference); change takes (Object) on R8-shrunk builds or
    // (Preference, Object) on standard androidx.
    fun resolveListenerFields(preferenceClass: Class<*>) {
        if (listenersResolved) return
        try {
            for (field in preferenceClass.declaredFields) {
                val type = field.type
                if (!type.isInterface) continue
                val method = type.declaredMethods.singleOrNull() ?: continue
                if (method.returnType != Boolean::class.javaPrimitiveType) continue
                val params = method.parameterTypes
                field.isAccessible = true

                when {
                    params.size == 1 && params[0] == preferenceClass -> clickField = field
                    params.size == 1 && params[0] == Any::class.java -> changeField = field
                    params.size == 2 && params[0] == preferenceClass && params[1] == Any::class.java ->
                        changeField = field
                }
            }
            listenersResolved = true
            log("listener fields: change=$changeField click=$clickField")
        } catch (t: Throwable) {
            log("listener fields failed: ${t.message}")
        }
    }

    fun listenerType(pref: Any, click: Boolean, classLoader: ClassLoader): Class<*>? {
        val field = if (click) clickField else changeField
        if (field != null) return field.type

        val name = if (click) "androidx.preference.Preference\$OnPreferenceClickListener"
        else "androidx.preference.Preference\$OnPreferenceChangeListener"
        try {
            return XposedHelpers.findClass(name, classLoader)
        } catch (t: Throwable) {
            // obfuscated
        }
        val avoid = if (click) listOf("change", "copy") else listOf("click", "copy", "longpress")
        return settersOf(pref, ::isInterfaceSetter)
            .firstOrNull { method -> avoid.none { method.name.lowercase().contains(it) } }
            ?.parameterTypes?.get(0)
    }

    private fun setListenerField(pref: Any, listener: Any, click: Boolean): Boolean {
        val field = (if (click) clickField else changeField) ?: return false
        return try {
            field.set(pref, listener)
            true
        } catch (t: Throwable) {
            false
        }
    }

    fun setOnPreferenceChangeListener(pref: Any, listener: Any) {
        if (setListenerField(pref, listener, click = false)) return
        if (!attachListener(pref, listener, "setOnPreferenceChangeListener", "change",
                listOf("click", "copy", "longpress"))
        ) log("setOnPreferenceChangeListener failed")
    }

    fun setOnPreferenceClickListener(pref: Any, listener: Any) {
        if (setListenerField(pref, listener, click = true)) return
        if (!attachListener(pref, listener, "setOnPreferenceClickListener", "click",
                listOf("change", "copy"))
        ) log("setOnPreferenceClickListener failed")
    }

    private fun attachListener(
        pref: Any,
        listener: Any,
        api: String,
        prefer: String,
        avoid: List<String>
    ): Boolean {
        try {
            XposedHelpers.callMethod(pref, api, listener)
            return true
        } catch (t: Throwable) {
            // scan below
        }

        val candidates = settersOf(pref, ::isInterfaceSetter)
            .filter { method -> avoid.none { method.name.lowercase().contains(it) } }
            .sortedByDescending { it.name.lowercase().contains(prefer) }

        for (method in candidates) {
            try {
                fire(pref, method, listener)
                log("$api via ${method.name}")
                return true
            } catch (t: Throwable) {
                // next candidate
            }
        }
        return false
    }
}
