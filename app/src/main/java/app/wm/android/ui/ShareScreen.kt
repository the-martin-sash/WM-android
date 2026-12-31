package app.wm.android.ui

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import app.wm.android.MainActivity
import app.wm.android.R
import app.wm.android.Store
import app.wm.android.Wm
import app.wm.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The file that goes out; it holds a key, so WM deletes it at its next start. */
object AccountFile {
    private const val NAME = "WM-account.json"
    private fun file(c: Context) = File(c.cacheDir, "share/$NAME")

    fun clear(c: Context) { File(c.cacheDir, "share").listFiles()?.forEach { it.delete() } }

    fun send(c: Context, a: Account) {
        val f = file(c)
        f.parentFile?.mkdirs()
        f.writeText(a.toText())
        val uri = FileProvider.getUriForFile(c, "app.wm.android.files", f)
        val i = Intent(Intent.ACTION_SEND).setType("application/json").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        i.clipData = ClipData.newRawUri(NAME, uri)
        c.startActivity(
            Intent.createChooser(i, null).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(c, MainActivity::class.java)))
        )
    }

    const val SUGGESTED = NAME
}

/** A free account for somebody else, made here, or a copy of our own. */
@Composable
fun ShareScreen(store: Store, back: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val cancel = remember { Cancel() }
    DisposableEffect(Unit) { onDispose { cancel.cancel() } }
    val own = remember { store.account }
    var new by rememberSaveable { mutableStateOf(true) }
    var made by remember { mutableStateOf<Account?>(null) }
    var busy by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf<Int?>(null) }

    val save = rememberLauncherForActivityResult(CreateDocument("application/json")) { uri ->
        val a = if (new) made else own
        if (uri != null && a != null) text = try {
            c.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(a.toText().toByteArray()) }
            R.string.share_saved
        } catch (e: Exception) {
            Wm.note("Account file: $e")
            R.string.share_not_saved
        }
    }

    fun make(): Account {
        val reg = Registrar(Env(File(c.applicationInfo.nativeLibraryDir), File(c.noBackupFilesDir, "core"), Wm::note), cancel)
        // through the tunnel, where nothing is blocked
        Wm.socks?.let { s ->
            for (host in listOf(WarpApi.HOST_NEW, WarpApi.HOST_OLD)) try {
                return reg.registerVia(Registrar.Road("our tunnel, $host", host, Dialers.socks(s)))
            } catch (e: Exception) {
                cancel.check()
                Wm.note("Account to share, $host: ${e.message}")
            }
        }
        return reg.register()
    }

    /** The account chosen, made first if it has to be. */
    fun with(then: (Account) -> Unit) {
        (if (new) made else own)?.let { return then(it) }
        busy = true
        text = R.string.share_making
        scope.launch {
            val a = withContext(Dispatchers.IO) {
                try { make() } catch (e: Exception) { Wm.note("Account to share: ${e.message}"); null }
            }
            busy = false
            made = a
            text = if (a == null) R.string.share_failed else R.string.share_made
            if (a != null) {
                Wm.note("Account to share: created")
                then(a)
            }
        }
    }

    Page(stringResource(R.string.set_share), back, {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.share_warning), Modifier.padding(bottom = 4.dp), Ink, style = Body.copy(fontSize = 16.sp))
            BigButton(stringResource(if (new && made == null) R.string.share_make_send else R.string.share_send), enabled = !busy) {
                with { try { AccountFile.send(c, it) } catch (e: Exception) { Wm.note("Account file: $e"); text = R.string.share_not_saved } }
            }
            BigButton(stringResource(R.string.share_save), enabled = !busy, outlined = true) {
                with { try { save.launch(AccountFile.SUGGESTED) } catch (e: Exception) { Wm.note("Account file: $e"); text = R.string.share_not_saved } }
            }
        }
    }) {
        Text(stringResource(R.string.share_text), Modifier.padding(bottom = 8.dp), Ink, style = Body.copy(fontSize = 16.sp))
        Column(Modifier.selectableGroup()) {
            Choice(stringResource(R.string.share_new), stringResource(R.string.share_new_note), new) { if (!busy) { new = true; text = null } }
            if (own != null) Choice(stringResource(R.string.share_copy), stringResource(R.string.share_copy_note), !new) { if (!busy) { new = false; text = null } }
        }
        text?.let { Text(stringResource(it), Modifier.padding(top = 16.dp), Ink, style = Body.copy(fontSize = 16.sp)) }
    }
}

/** An account file was opened with WM: the user decides. */
@Composable
fun TakeAccount(have: Boolean, no: () -> Unit, yes: () -> Unit) = Dialog(no) {
    Column(Modifier.fillMaxWidth().background(Paper, RoundedCornerShape(28.dp)).padding(24.dp), Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.take_title), Modifier.semantics { heading() }, Ink, style = Section.copy(fontSize = 24.sp, lineHeight = 29.sp))
        Text(stringResource(if (have) R.string.take_text else R.string.take_text_first), Modifier.padding(bottom = 8.dp), Ink, style = Body.copy(fontSize = 16.sp))
        BigButton(stringResource(R.string.take_yes), onClick = yes)
        BigButton(stringResource(R.string.do_cancel), outlined = true, onClick = no)
    }
}
