package id.pribadi.akun.autofill

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.CancellationSignal
import android.service.autofill.AutofillService
import android.service.autofill.Dataset
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.service.autofill.SaveCallback
import android.service.autofill.SaveRequest
import android.view.autofill.AutofillId
import android.widget.RemoteViews
import id.pribadi.akun.R
import java.util.concurrent.atomic.AtomicInteger

/**
 * Offers one "Fill from AKUN" entry on login fields. It holds no vault data: tapping it opens
 * [AutofillPickerActivity], and a password leaves the vault only once the user has picked a record.
 */
class AkunAutofillService : AutofillService() {

    override fun onFillRequest(request: FillRequest, cancel: CancellationSignal, callback: FillCallback) {
        val structure = request.fillContexts.lastOrNull()?.structure
        val app = structure?.activityComponent?.packageName
        val form = if (structure == null || app == null || app == packageName) {
            null
        } else {
            LoginForm.fromStructure(structure)
        }
        callback.onSuccess(if (form == null || app == null) null else buildResponse(this, form, app))
    }

    /** Never requested, because no response asks Android to save anything. */
    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) = callback.onSuccess()

    companion object {
        private val nextRequest = AtomicInteger()

        fun buildResponse(context: Context, form: LoginForm<AutofillId>, app: String): FillResponse {
            val intent = Intent(context, AutofillPickerActivity::class.java)
                .putExtra(AutofillPickerActivity.EXTRA_USERNAME_ID, form.username)
                .putExtra(AutofillPickerActivity.EXTRA_PASSWORD_ID, form.password)
                .putExtra(AutofillPickerActivity.EXTRA_DOMAIN, form.domain)
                .putExtra(AutofillPickerActivity.EXTRA_HTTPS, form.https)
                .putExtra(AutofillPickerActivity.EXTRA_APP, app)
            // Android adds its own extras to this intent. It names our activity, so nobody can redirect it.
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pending = PendingIntent.getActivity(
                context,
                nextRequest.incrementAndGet(),
                intent,
                PendingIntent.FLAG_CANCEL_CURRENT or mutable
            )
            val dataset = Dataset.Builder(entry(context, context.getString(R.string.autofill_entry)))
            listOfNotNull(form.username, form.password).forEach { dataset.setValue(it, null) }
            dataset.setAuthentication(pending.intentSender)
            return FillResponse.Builder().addDataset(dataset.build()).build()
        }

        fun entry(context: Context, text: String) =
            RemoteViews(context.packageName, R.layout.item_autofill_entry).apply {
                setTextViewText(R.id.txtAutofillEntry, text)
            }
    }
}
