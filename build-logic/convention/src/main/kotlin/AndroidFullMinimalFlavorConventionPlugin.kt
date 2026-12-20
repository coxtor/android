import com.android.build.api.dsl.ApplicationExtension
import io.homeassistant.companion.android.getPluginId
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.apply
import org.gradle.kotlin.dsl.getByType

/**
 * A convention plugin that configures product flavors for Android application modules,
 * creating a `version` flavor dimension with `full` and `minimal` flavors.
 *
 * This plugin automates the setup of common flavor configurations, including:
 * - Defining the `version` flavor dimension.
 * - Creating the `minimal` flavor with the application ID suffix `.minimal` and the version name suffix `-minimal`.
 * - Creating the `full` flavor with no application ID or version name suffix.
 * - Generating a list of all application IDs (including suffixes) into the `BuildConfig` as `APPLICATION_IDS`,
 *   led by the suffixed `minimal` ID when the `APPLICATION_ID_SUFFIX` environment variable is set.
 * - Targeting the `fullDebug` variant with the screenshot test suites of the module.
 *
 * This plugin expects the Android Application Gradle plugin to be applied to the project.
 */
class AndroidFullMinimalFlavorConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            apply(plugin = libs.plugins.android.application.getPluginId())

            extensions.getByType<ApplicationExtension>().apply {
                flavorDimensions.add("version")
                productFlavors {
                    create("minimal") {
                        applicationIdSuffix = ".minimal"
                        versionNameSuffix = "-minimal"
                    }
                    create("full") {
                        applicationIdSuffix = ""
                        versionNameSuffix = "-full"
                    }

                    // Generate a list of application ids into BuildConfig
                    val ids = productFlavors.associate {
                        it.name to "${it.applicationId ?: defaultConfig.applicationId}${it.applicationIdSuffix}"
                    }
                    // A minimal release built with APPLICATION_ID_SUFFIX goes first, so NFC tags open it.
                    val suffixedId = System.getenv("APPLICATION_ID_SUFFIX")?.let { suffix -> ids["minimal"] + suffix }
                    val values = (listOfNotNull(suffixedId) + ids.values).joinToString { "\"$it\"" }

                    defaultConfig.buildConfigField("String[]", "APPLICATION_IDS", "{$values}")
                }

                testOptions.screenshotTests.configureEach {
                    targetVariants.add("fullDebug")
                }
            }
        }
    }
}
