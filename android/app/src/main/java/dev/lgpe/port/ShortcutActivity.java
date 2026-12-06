package dev.lgpe.port;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * What a home-screen shortcut starts (GamePickerActivity.addToHomeScreen): it hands its cart to the picker and closes.
 * Launchers start a shortcut with FLAG_ACTIVITY_CLEAR_TASK, which on the picker itself cleared the app's task and so
 * ended a running game. This activity has a task of its own (its own taskAffinity, manifest), so only that task is
 * cleared; the picker then opens in the app's task, over the game if one runs (it goes back to it, or asks). Without
 * CLEAR_TOP the system only brought that task forward (its first intent was the picker's) and dropped the cart; with it,
 * an open picker gets the cart in onNewIntent and otherwise a new one is put over the game.
 */
public final class ShortcutActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        String cart = getIntent().getStringExtra(GamePickerActivity.EXTRA_CART);
        if (cart != null)
            startActivity(new Intent(this, GamePickerActivity.class).putExtra(GamePickerActivity.EXTRA_CART, cart)
                              .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                                        | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
        overridePendingTransition(0, 0);
    }
}
