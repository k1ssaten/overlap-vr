package io.github.haor.overlap

import org.json.JSONArray
import org.json.JSONObject

/** Head poses for the PC. The caller holds this object's lock. */
internal class Batches {
    private val rows = ArrayList<HeadPose>()
    private var frameStart: HeadPose? = null

    fun add(p: HeadPose) {
        check(Thread.holdsLock(this))
        rows += p
        if (rows.size > 200) rows.subList(0, 100).clear()
    }

    fun changed(p: HeadPose) = p.local !== frameStart?.local

    // A new PC needs the transform again, including for poses that are already in the queue.
    fun newLink() {
        check(Thread.holdsLock(this))
        frameStart = null
    }

    fun newWorld() {
        newLink()
        rows.clear()
    }

    // Keep each batch in one frame, including the backlog at the start of a link.
    fun send(host: Host, room: String, recheck: Boolean) {
        check(Thread.holdsLock(this))
        var i = 0
        while (i < rows.size) {
            val first = rows[i]
            val local = first.local
            val s = JSONArray()
            val message = JSONObject().put("t", "p").put("room", room).put("s", s)
            if (recheck) message.put("recheck", true)
            if (changed(first)) {
                frameStart =
                    if (local == null) null
                    else {
                        val transform = JSONArray()
                        local.p.forEach(transform::put)
                        wxyz(local.r).forEach(transform::put)
                        message.put("local", transform)
                        first
                    }
            }
            frameStart?.let { message.put("since", it.t) }
            do {
                val r = rows[i++]
                val pose = JSONArray().put(r.t)
                r.p.forEach(pose::put)
                r.q.forEach(pose::put)
                s.put(pose)
            } while (i < rows.size && rows[i].local === local)
            host.send(message)
        }
        rows.clear()
    }
}
