package com.thomaswcode.dictationapp.core.session

import com.thomaswcode.dictationapp.core.insertion.ForegroundContext
import kotlinx.coroutines.CompletableDeferred

/**
 * A dictation another app asked for (Android's DictateActivity): the same session as the bubble's, but its text goes back
 * to that app instead of into a field. [context] stands for the field: the caller's package and name, so its app rule
 * (tone and cleanup level) applies and History shows where the words went.
 */
class CallerRequest(val context: ForegroundContext) {
    /**
     * The cleaned-up text, or null once the dictation ends without any (discarded, nothing heard, failed, refused while
     * another runs). The caller completes it with null itself when it stops waiting ([abandon]); a text finished after
     * that goes onto the clipboard instead.
     */
    val text = CompletableDeferred<String?>()

    /**
     * Whether the caller took the text ([took]) or stopped waiting first ([abandon]). A text is counted as handed back
     * only once taken: completing [text] only schedules the caller's work, which its screen closing can still stop.
     */
    val taken = CompletableDeferred<Boolean>()

    /** The caller has the text (its result is set). */
    fun took() {
        taken.complete(true)
    }

    /** The caller has stopped waiting (its screen closed). */
    fun abandon() {
        text.complete(null)
        taken.complete(false)
    }
}
