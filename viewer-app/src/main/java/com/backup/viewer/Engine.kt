package com.backup.viewer

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

const val SMS = "sms"
const val CALLS = "calls"
const val CONTACTS = "contacts"
val SECTIONS = listOf(SMS, CALLS, CONTACTS)

/**
 * يستمع إلى users/{uid}/meta/state و files و updates في Firestore مباشرة
 * فور تسجيل الدخول بنفس حساب المستخدم في التطبيق رقم 1.
 */
object Engine {
    var version by mutableIntStateOf(0)
    var status by mutableStateOf("جارٍ الاتصال...")
    var ready by mutableStateOf(false)
    var errorMsg by mutableStateOf<String?>(null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var metaReg: ListenerRegistration? = null
    private var updReg: ListenerRegistration? = null
    private var curEpoch = 0L

    fun file(c: Context, s: String) = File(c.filesDir, "$s.txt")
    private fun prefs(c: Context) = c.getSharedPreferences("viewer", Context.MODE_PRIVATE)
    private fun nowText() = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    fun wipe(c: Context) {
        SECTIONS.forEach { file(c, it).delete() }
        prefs(c).edit().clear().apply()
        ready = false
        version++
    }

    fun stop() {
        metaReg?.remove(); metaReg = null
        updReg?.remove(); updReg = null
        curEpoch = 0L
    }

    private fun firestore(): FirebaseFirestore =
        FirebaseFirestore.getInstance(BuildConfig.FIRESTORE_DB_ID)

    fun start(c: Context) {
        stop()
        val app = c.applicationContext
        val uid = FirebaseAuth.getInstance().currentUser?.uid
        if (uid == null) {
            ready = false
            status = "يرجى تسجيل الدخول"
            return
        }
        errorMsg = null
        val p = prefs(app)
        if (p.getString("uid", null) != uid) {
            wipe(app)
            prefs(app).edit().putString("uid", uid).apply()
        }
        ready = prefs(app).getLong("epoch", 0L) != 0L
        status = if (ready) "جارٍ التحديث..." else "متصل • بانتظار النسخة الأولى من التطبيق 1..."
        val db = firestore()
        metaReg = db.collection("users").document(uid).collection("meta").document("state")
            .addSnapshotListener { snap, err ->
                if (err != null) {
                    errorMsg = err.message ?: "تعذرت القراءة من Firestore"
                    status = "تعذر الاتصال"
                    return@addSnapshotListener
                }
                val epoch = snap?.getLong("epoch") ?: return@addSnapshotListener
                val raw = snap.get("parts") as? Map<*, *> ?: emptyMap<Any, Any>()
                val parts = HashMap<String, Int>()
                for (s in SECTIONS) parts[s] = (raw[s] as? Number)?.toInt() ?: 0
                scope.launch { mutex.withLock { onEpoch(app, uid, epoch, parts) } }
            }
    }

    private suspend fun onEpoch(c: Context, uid: String, epoch: Long, parts: Map<String, Int>) {
        val p = prefs(c)
        if (p.getLong("epoch", 0L) != epoch) {
            status = "جارٍ تنزيل النسخة الأولى..."
            try {
                val files = firestore().collection("users").document(uid).collection("files")
                for (s in SECTIONS) {
                    val tmp = File(c.cacheDir, "$s.dl")
                    tmp.writeText("")
                    val n = parts[s] ?: 0
                    for (i in 0 until n) {
                        val d = files.document("${epoch}_${s}_$i").get().await()
                        val t = d.getString("text") ?: throw IllegalStateException("missing part")
                        tmp.appendText(t, Charsets.UTF_8)
                    }
                    tmp.copyTo(file(c, s), overwrite = true)
                    tmp.delete()
                }
            } catch (e: Exception) {
                status = "تعذر التنزيل، ستتم إعادة المحاولة..."
                scope.launch { delay(15_000); mutex.withLock { onEpoch(c, uid, epoch, parts) } }
                return
            }
            p.edit().putLong("epoch", epoch).putStringSet("applied", emptySet()).apply()
            ready = true
            version++
        }
        status = "متصل • " + nowText()
        if (epoch != curEpoch) {
            curEpoch = epoch
            attachUpdates(c, uid, epoch)
        }
    }

    private fun attachUpdates(c: Context, uid: String, epoch: Long) {
        updReg?.remove()
        updReg = firestore().collection("users").document(uid).collection("updates")
            .whereEqualTo("uid", uid)
            .addSnapshotListener { snap, _ ->
                if (snap == null) return@addSnapshotListener
                val docs = snap.documents.mapNotNull { d -> d.data?.let { m -> Pair(d.id, m) } }
                scope.launch { mutex.withLock { applyUpdates(c, epoch, docs) } }
            }
    }

    private fun applyUpdates(c: Context, epoch: Long, docs: List<Pair<String, Map<String, Any>>>) {
        if (epoch != curEpoch) return
        val p = prefs(c)
        val applied = HashSet(p.getStringSet("applied", emptySet()) ?: emptySet())
        val fresh = docs.filter { it.first !in applied && (it.second["epoch"] as? Number)?.toLong() == epoch }
            .sortedBy { (it.second["ts"] as? Number)?.toLong() ?: 0L }
        if (fresh.isEmpty()) return
        val bySection = HashMap<String, StringBuilder>()
        for (d in fresh) {
            val s = d.second["section"] as? String ?: continue
            val line = d.second["line"] as? String ?: continue
            bySection.getOrPut(s) { StringBuilder() }.append(line).append('\n')
            applied.add(d.first)
        }
        for ((s, sb) in bySection) {
            if (s in SECTIONS) file(c, s).appendText(sb.toString(), Charsets.UTF_8)
        }
        p.edit().putStringSet("applied", applied).apply()
        status = "آخر تحديث • " + nowText()
        version++
    }
}
