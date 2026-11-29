package app.tapir.agent.hand.client

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import app.tapir.agent.hand.HandProtocol

/**
 * Receives the hand's binder. Declared (exported, authority `${applicationId}.hand`) in the hand
 * module's manifest, so it merges into every host app. Only [call] with method "attach" does
 * anything; it accepts the binder only from uid shell/root carrying the current one-time token
 * (see [HandConnection.attach]). All other provider operations are unsupported.
 */
class HandProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        context?.let { HandConnection.init(it.applicationContext) }
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != HandProtocol.METHOD_ATTACH) return null
        return HandConnection.attach(Binder.getCallingUid(), extras)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
