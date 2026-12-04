package com.pilipala.emby;

import android.app.Activity;
import android.app.Dialog;
import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import java.lang.ref.WeakReference;
import java.util.*;

/** Android lifecycle adapter. Registry keys AND values are weak; it cannot root
 * an Activity through a callback. Explicit closeFor complements decor detach. */
public final class AccountDialogTask {
    private static final Map<Activity, List<WeakReference<AccountTask<?>>>> OWNERS =
            new WeakHashMap<Activity, List<WeakReference<AccountTask<?>>>>();
    private AccountDialogTask() {}
    public static <T> AccountTask<T> bind(final Activity activity, final Dialog dialog,
            final AccountTask.Guard context, AccountTask.Callback<T> callback) {
        final Handler handler = new Handler(Looper.getMainLooper());
        final AccountTask<T> owner = new AccountTask<T>(new AccountTask.Ui() {
            public boolean post(Runnable action) { return handler.post(action); }
            public void remove(Runnable action) { handler.removeCallbacks(action); }
        }, new AccountTask.Guard() {
            public boolean active() {
                return dialog.isShowing() && !activity.isFinishing()
                        && (context == null || context.active());
            }
        }, callback);
        synchronized (OWNERS) {
            List<WeakReference<AccountTask<?>>> tasks = OWNERS.get(activity);
            if (tasks == null) { tasks = new ArrayList<WeakReference<AccountTask<?>>>(); OWNERS.put(activity, tasks); }
            for (Iterator<WeakReference<AccountTask<?>>> it = tasks.iterator(); it.hasNext();) if (it.next().get() == null) it.remove();
            tasks.add(new WeakReference<AccountTask<?>>(owner));
        }
        final View decor = dialog.getWindow().getDecorView();
        final View.OnAttachStateChangeListener attachment = new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View view) {}
            public void onViewDetachedFromWindow(View view) { owner.close(); }
        };
        decor.addOnAttachStateChangeListener(attachment);
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            public void onDismiss(DialogInterface ignored) {
                owner.close(); decor.removeOnAttachStateChangeListener(attachment);
                synchronized (OWNERS) {
                    List<WeakReference<AccountTask<?>>> tasks = OWNERS.get(activity);
                    if (tasks != null) {
                        for (Iterator<WeakReference<AccountTask<?>>> it = tasks.iterator(); it.hasNext();) {
                            AccountTask<?> value = it.next().get(); if (value == null || value == owner) it.remove();
                        }
                        if (tasks.isEmpty()) OWNERS.remove(activity);
                    }
                }
            }
        });
        return owner;
    }
    public static void closeFor(Activity activity) {
        List<WeakReference<AccountTask<?>>> tasks;
        synchronized (OWNERS) { tasks = OWNERS.remove(activity); }
        if (tasks != null) for (WeakReference<AccountTask<?>> ref : tasks) { AccountTask<?> task = ref.get(); if (task != null) task.close(); }
    }
}
