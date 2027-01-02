package org.chromium.net

// Stand-in for the engine Gboard builds at runtime; NetworkBlocker looks its
// builder up by this exact name.
class CronetEngine {

    class Builder {
        fun build(): CronetEngine = CronetEngine()
    }

    fun newUrlRequestBuilder(url: String): String = url
}
