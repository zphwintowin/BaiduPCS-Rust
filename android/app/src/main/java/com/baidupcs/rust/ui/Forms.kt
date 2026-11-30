package com.baidupcs.rust.ui

/** Return the option index, using [fallback] when a stored key is unknown. */
fun indexOfKey(keys: Array<String>, key: String, fallback: Int = 0): Int =
    keys.indexOf(key).let { if (it >= 0) it else fallback }
