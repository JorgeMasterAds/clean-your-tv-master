package io.cleanyourtv.ui;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.widget.Toast;

/**
 * Android's installer answers here (the IntentSender given to PackageInstaller.Session.commit). "Needs the user" opens the
 * installer's confirmation screen; a failure is said in plain words. On success the system restarts the app by itself.
 */
public class UpdateReceiver extends BroadcastReceiver {
    static final String ACTION = "io.cleanyourtv.ui.UPDATE_RESULT";

    @SuppressWarnings("deprecation")
    @Override public void onReceive(Context c, Intent i) {
        int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    c.startActivity(confirm);
                } catch (RuntimeException e) {
                    Toast.makeText(c, Ui.tr("Não consegui abrir a tela de instalação do Android.", "Couldn't open Android's install screen."), Toast.LENGTH_LONG).show();
                }
            }
            return;
        }
        if (status == PackageInstaller.STATUS_SUCCESS) return;
        String reason;
        switch (status) {
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                reason = Ui.tr("A instalação foi cancelada.", "The install was cancelled.");
                break;
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                reason = Ui.tr("A atualização não bate com o app instalado (outra assinatura). Desinstalar e instalar de novo resolve, mas apaga as configurações.",
                        "The update doesn't match the installed app (another signature). Uninstalling and installing again fixes it but clears the settings.");
                break;
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                reason = Ui.tr("Falta espaço na TV.", "Not enough space on the TV.");
                break;
            case PackageInstaller.STATUS_FAILURE_BLOCKED:
                reason = Ui.tr("A TV bloqueou a instalação.", "The TV blocked the install.");
                break;
            default:
                reason = Ui.tr("O Android não instalou (código " + status + ").", "Android didn't install it (code " + status + ").");
        }
        Toast.makeText(c, reason, Toast.LENGTH_LONG).show();
    }
}
