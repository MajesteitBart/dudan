package nl.bartvandermeeren.dudan.data

import android.appwidget.AppWidgetManager
import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.ui.components.GlassSheet
import nl.bartvandermeeren.dudan.ui.components.SheetChoice
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import nl.bartvandermeeren.dudan.ui.theme.Palette

/** Only display preferences live here. Thread choices stay in the encrypted account inbox. */
internal class WidgetOptions(context: Context, private val id: Int) {
    private val prefs = context.getSharedPreferences("widget_options", Context.MODE_PRIVATE)
    val mode = WidgetMode.entries.firstOrNull { it.name == prefs.getString("mode$id", null) } ?: WidgetMode.PriorityFirst
    val page = prefs.getInt("page$id", 0)

    fun choose(mode: WidgetMode) = prefs.edit().putString("mode$id", mode.name).remove("page$id").apply()
    fun goTo(page: Int) = prefs.edit().putInt("page$id", page).apply()
    fun delete() = prefs.edit().remove("mode$id").remove("page$id").apply()
}

class WidgetModeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (id !in widgetIds(this)) {
            finish()
            return
        }
        val options = WidgetOptions(this, id)
        fun select(mode: WidgetMode) {
            options.choose(mode)
            LatestMessagesWidget.refresh(this)
            finish()
        }
        enableEdgeToEdge()
        setContent {
            DudanTheme {
                GlassSheet(onDismiss = { finish() }) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(stringResource(R.string.widget_choose), Modifier.padding(horizontal = 24.dp, vertical = 10.dp),
                            style = MaterialTheme.typography.titleLarge, color = Palette.TextPrimary)
                        SheetChoice(stringResource(R.string.widget_first), stringResource(R.string.widget_first_detail),
                            options.mode == WidgetMode.PriorityFirst, { select(WidgetMode.PriorityFirst) }, singleLine = false)
                        SheetChoice(stringResource(R.string.widget_only), stringResource(R.string.widget_only_detail),
                            options.mode == WidgetMode.PriorityOnly, { select(WidgetMode.PriorityOnly) }, singleLine = false)
                        SheetChoice(stringResource(R.string.widget_title), stringResource(R.string.widget_latest_detail),
                            options.mode == WidgetMode.Latest, { select(WidgetMode.Latest) }, singleLine = false)
                    }
                }
            }
        }
    }
}
