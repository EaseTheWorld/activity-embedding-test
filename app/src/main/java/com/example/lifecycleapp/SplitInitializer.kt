package com.example.lifecycleapp

import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.startup.Initializer
import androidx.window.embedding.ActivityFilter
import androidx.window.embedding.ActivityRule
import androidx.window.embedding.EmbeddingAnimationBackground
import androidx.window.embedding.EmbeddingAnimationParams
import androidx.window.embedding.RuleController
import androidx.window.embedding.SplitAttributes
import androidx.window.embedding.SplitPairFilter
import androidx.window.embedding.SplitPairRule
import androidx.window.embedding.SplitRule
import com.example.core.item.AppConfig

const val ACTION_SETTINGS_EMBED = "com.example.carsettings.ACTION_SETTINGS_EMBED"
const val ACTION_FULL_TASK_DIALOG = "com.example.carsettings.ACTION_FULL_TASK_DIALOG"

/**
 * Configures Jetpack WindowManager rules at startup using an explicit mode branch:
 * - Wide Mode (`!AppConfig.isOverlayMode`):
 *   Uses pure `SplitPairRule` (`PrimaryActivity` [35%] <-> `*` [65%]). No Overlay is used.
 * - Narrow Mode (`AppConfig.isOverlayMode`):
 *   Uses `ActivityRule(alwaysExpand = true)` (no `SplitPairRule` and no Dummy Primary) so content
 *   activities (`HomeActivity` + categories, including external plugins) run inside an organized
 *   fullscreen TaskFragment beneath `PrimaryActivity`'s Always-On-Top Pinned Overlay.
 */
class SplitInitializer : Initializer<RuleController> {

    companion object {
        var isOverlayDrawerExpanded: Boolean = false

        @Volatile
        private var lastInitializedOverlayMode: Boolean? = null

        fun getLastInitializedOverlayMode(): Boolean? = lastInitializedOverlayMode

        /**
         * Ensures WindowManager embedding rules are initialized ONLY for the currently active mode
         * (`Wide Split` vs `Narrow Overlay`) and skips redundant re-initialization if the mode has not changed.
         */
        fun ensureInitialized(context: Context, targetOverlayMode: Boolean? = null) {
            val currentMode = targetOverlayMode ?: AppConfig.isOverlayMode(context)
            if (lastInitializedOverlayMode == currentMode) {
                return
            }
            SplitInitializer().create(context.applicationContext, currentMode)
        }
    }

    override fun create(context: Context): RuleController = create(context, null)

    fun create(context: Context, forcedOverlayMode: Boolean?): RuleController {
        val ruleController = RuleController.getInstance(context)
        val isNarrowOverlayMode = forcedOverlayMode ?: AppConfig.isOverlayMode(context)
        lastInitializedOverlayMode = isNarrowOverlayMode

        if (isNarrowOverlayMode) {
            // Narrow Mode:
            // Pure native Android Activity stack with CLEAR_TOP | SINGLE_TOP.
            // No WindowManager SplitPairRules or TaskFragment Embedding rules required!
            ruleController.setRules(emptySet())
            Log.d("LifecycleLog", "[SplitInitializer] Initialized Narrow Mode: No SplitRules required (pure native Activity stack)")
        } else {
            // Wide Mode:
            // Standard LTR Split: ListActivity (Primary, 35% left) <-> Content (Secondary, 65% right)
            val listComponent = ComponentName(context, ListActivity::class.java)
            val wildcardComponent = ComponentName("*", "*")

            val animParams = EmbeddingAnimationParams.Builder()
                .setAnimationBackground(EmbeddingAnimationBackground.DEFAULT)
                .setChangeAnimation(EmbeddingAnimationParams.AnimationSpec.DEFAULT)
                .setOpenAnimation(EmbeddingAnimationParams.AnimationSpec.DEFAULT)
                .setCloseAnimation(EmbeddingAnimationParams.AnimationSpec.DEFAULT)
                .build()

            val ltrSplitAttributes = SplitAttributes.Builder()
                .setSplitType(SplitAttributes.SplitType.ratio(AppConfig.PRIMARY_DRAWER_RATIO))
                .setLayoutDirection(SplitAttributes.LayoutDirection.LEFT_TO_RIGHT)
                .setAnimationParams(animParams)
                .build()

            val opaqueListComponent = ComponentName(context, OpaqueBgListActivity::class.java)
            val opaqueDetail1Component = ComponentName(context, OpaqueBgDetailActivity::class.java)
            val opaqueDetail2Component = ComponentName(context, OpaqueBgDetail2Activity::class.java)
            val externalOpaqueDetailComponent = ComponentName(
                "com.example.carsettings.light",
                "com.example.feature.light.ExternalOpaqueBgActivity"
            )
            val externalOpaqueDetail2Component = ComponentName(
                "com.example.carsettings.light",
                "com.example.feature.light.ExternalOpaqueBg2Activity"
            )
            val dynListComponent = ComponentName(context, DynBgListActivity::class.java)
            val dynDetail1Component = ComponentName(context, DynBgDetailActivity::class.java)
            val dynDetail2Component = ComponentName(context, DynBgDetail2Activity::class.java)
            val scvhListComponent = ComponentName(context, ScvhListActivity::class.java)
            val scvhDetail1Component = ComponentName(context, ScvhBgPickerDetail1Activity::class.java)
            val scvhExternalDetail2Component = ComponentName(
                "com.example.carsettings.light",
                "com.example.feature.light.ScvhExternalDetail2Activity"
            )

            val splitRule = SplitPairRule.Builder(
                setOf(
                    SplitPairFilter(listComponent, wildcardComponent, null),
                    SplitPairFilter(listComponent, wildcardComponent, ACTION_SETTINGS_EMBED),
                    SplitPairFilter(opaqueListComponent, opaqueDetail1Component, null),
                    SplitPairFilter(opaqueListComponent, opaqueDetail2Component, null),
                    SplitPairFilter(opaqueListComponent, externalOpaqueDetailComponent, null),
                    SplitPairFilter(opaqueListComponent, externalOpaqueDetail2Component, null),
                    SplitPairFilter(dynListComponent, dynDetail1Component, null),
                    SplitPairFilter(dynListComponent, dynDetail2Component, null),
                    SplitPairFilter(scvhListComponent, scvhDetail1Component, null),
                    SplitPairFilter(scvhListComponent, scvhExternalDetail2Component, null)
                )
            )
                .setMinWidthDp(0)
                .setMinHeightDp(0)
                .setMinSmallestWidthDp(0)
                .setDefaultSplitAttributes(ltrSplitAttributes)
                .setFinishPrimaryWithSecondary(SplitRule.FinishBehavior.NEVER)
                .setFinishSecondaryWithPrimary(SplitRule.FinishBehavior.ALWAYS)
                .setClearTop(false)
                .build()

            val fullTaskDialogRule = ActivityRule.Builder(
                setOf(ActivityFilter(wildcardComponent, ACTION_FULL_TASK_DIALOG))
            )
                .setAlwaysExpand(true)
                .build()

            ruleController.setRules(setOf(splitRule, fullTaskDialogRule))
            Log.d("LifecycleLog", "[SplitInitializer] Initialized Wide Mode (LTR Split + FullTaskDialog alwaysExpand)")
        }

        return ruleController
    }

    override fun dependencies(): List<Class<out Initializer<*>>> = emptyList()
}
