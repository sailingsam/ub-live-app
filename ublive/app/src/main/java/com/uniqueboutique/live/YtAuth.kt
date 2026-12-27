package com.uniqueboutique.live

import android.accounts.Account
import android.accounts.AccountManager
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.AccountPicker
import com.google.android.gms.common.api.Scope

/**
 * Asks Google for permission to manage the YouTube channel. The first time Google shows its own
 * account and consent screens; after that the answer comes back silently.
 * Must be created while the Activity is being created.
 */
class YtAuth(private val activity: ComponentActivity) {

  private var callback: ((String?) -> Unit)? = null

  private val launcher =
    activity.registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
      val token = try {
        Identity.getAuthorizationClient(activity).getAuthorizationResultFromIntent(result.data).accessToken
      } catch (e: Exception) {
        Log.w(TAG, "google sign-in not finished: ${e.message}")
        null
      }
      deliver(token)
    }

  private var pickCallback: ((String?) -> Unit)? = null

  private val picker =
    activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
      val cb = pickCallback
      pickCallback = null
      cb?.invoke(result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)?.takeIf { it.isNotBlank() })
    }

  /**
   * Always shows the phone's list of Google accounts (with "add account"), so the channel can be
   * changed. Without this Google silently reuses the account that was allowed first.
   * @param done gets the chosen account's e-mail, or null when cancelled.
   */
  fun pickAccount(done: (String?) -> Unit) {
    pickCallback = done
    try {
      val options = AccountPicker.AccountChooserOptions.Builder()
        .setAllowableAccountsTypes(listOf("com.google"))
        .setAlwaysShowAccountPicker(true)
        .build()
      picker.launch(AccountPicker.newChooseAccountIntent(options))
    } catch (e: Exception) {
      Log.w(TAG, "could not open account list: ${e.message}")
      pickCallback = null
      done(null)
    }
  }

  /**
   * @param account e-mail of the Google account to use; "" lets Google decide (older installs).
   * @param done gets a short-lived access token, or null when the person cancelled or it failed.
   */
  fun token(account: String = "", done: (String?) -> Unit) {
    callback = done
    val builder = AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(SCOPE)))
    if (account.isNotBlank()) builder.setAccount(Account(account, "com.google"))
    val request = builder.build()
    try {
      Identity.getAuthorizationClient(activity).authorize(request)
        .addOnSuccessListener { result ->
          val pending = result.pendingIntent
          if (result.hasResolution() && pending != null) {
            try {
              launcher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
            } catch (e: Exception) {
              Log.w(TAG, "could not open google sign-in: ${e.message}")
              deliver(null)
            }
          } else deliver(result.accessToken)
        }
        .addOnFailureListener { e ->
          Log.w(TAG, "google authorize failed: ${e.message}")
          deliver(null)
        }
    } catch (e: Exception) {
      Log.w(TAG, "google play services problem: ${e.message}")
      deliver(null)
    }
  }

  private fun deliver(token: String?) {
    val cb = callback
    callback = null
    cb?.invoke(token?.takeIf { it.isNotBlank() })
  }

  companion object {
    private const val TAG = "UBLive"
    const val SCOPE = "https://www.googleapis.com/auth/youtube"
  }
}
