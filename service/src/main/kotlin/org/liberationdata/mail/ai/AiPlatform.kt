package org.liberationdata.mail.ai

import com.embabel.agent.api.common.AiBuilder
import com.embabel.agent.api.common.Asyncer
import com.embabel.agent.autoconfigure.platform.AgentPlatformAutoConfiguration
import com.embabel.agent.autoconfigure.platform.ScanConfiguration
import com.embabel.agent.spi.config.spring.AgentPlatformConfiguration
import com.embabel.agent.spi.config.spring.EmbeddingTrackingConfiguration
import com.embabel.common.core.config.CommonPlatformPropertiesLoader
import org.liberationdata.mail.models.Models
import org.liberationdata.mail.models.Priority
import org.liberationdata.mail.models.Role
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import java.util.concurrent.CompletableFuture

/**
 * Embabel's agent platform, loaded (#714): a Spring context of its own beside Mail's service, which has none, with Mail's
 * [Models] as its only models ([mailLlm]: the understand role, at each priority, and again for [Propositions.Extraction.EACH]). No web server, no MCP client, no
 * embedding model (nothing here embeds yet). rag-graph isn't in it: [Passages] opens it beside, with Drivine alone (#413).
 */
class AiPlatform private constructor(private val context: ConfigurableApplicationContext) : AutoCloseable {
    /** Embabel's Ai, what Dice asks models through. */
    val ai: com.embabel.agent.api.common.Ai = context.getBean(AiBuilder::class.java).ai()

    override fun close() = context.close()

    companion object {
        /** Held: java.util.logging keeps its loggers only while they are referred to. */
        private val quiet = java.util.logging.Logger.getLogger("org.hibernate.validator")

        /** The model Dice asks, at [priority]: the understand role's, as Mail's other reading of mail. */
        fun llm(priority: Priority): String = nameOf(Role.UNDERSTAND, priority)

        /** The same model, for one message at a time ([Propositions.Extraction.EACH]): its answers held to [Propositions.eachGrammar]. */
        fun eachLlm(priority: Priority): String = "${llm(priority)}-each"

        /** Loads it: about 1–2 s, more on a cold disk (#412). Throws what stops it. */
        fun load(models: Models): AiPlatform {
            // Spring leaves logging as it is: Mail's own lines and slf4j-simple's (simplelogger.properties). Hibernate
            // Validator (Embabel's validation of answers) logs through java.util.logging: its version at each start, no more.
            System.setProperty("org.springframework.boot.logging.LoggingSystem", "none")
            quiet.level = java.util.logging.Level.WARNING
            val context = SpringApplicationBuilder(Config::class.java)
                .web(WebApplicationType.NONE)
                .initializers(ApplicationContextInitializer<ConfigurableApplicationContext> {
                    it.beanFactory.registerSingleton("mailModels", models)
                    it.beanFactory.addBeanPostProcessor(OnCallersThread.instead)
                })
                .registerShutdownHook(false)
                .logStartupInfo(false)
                // As arguments: Embabel's own properties files win over an application's defaults.
                .run(
                    "--embabel.models.default-llm=${llm(Priority.BACKGROUND)}",
                    "--spring.main.banner-mode=off",
                    "--spring.ai.mcp.client.enabled=false",
                    // A model's answer that doesn't parse is asked for once more, not ten times (Embabel's default): each is
                    // seconds of a small model's time, and a model that isn't there (Models' own errors) isn't there the next time.
                    "--embabel.agent.platform.llm-operations.data-binding.max-attempts=2",
                )
            return AiPlatform(context)
        }
    }

    /**
     * Embabel's async work on the thread that asks for it. Embabel runs each model call on a thread of its executor and
     * waits for it, so interrupting the thread that asked would leave the call going: here it is that thread's own, so
     * interrupting it cancels the call, as with every [Models] call ([Models]' own time limits stand for Embabel's).
     */
    internal object OnCallersThread : Asyncer {
        override fun <T> async(block: () -> T): CompletableFuture<T> = try {
            CompletableFuture.completedFuture(block())
        } catch (e: Throwable) {
            CompletableFuture.failedFuture(e)
        }

        override fun <T, R> parallelMap(items: Collection<T>, maxConcurrency: Int, transform: (T) -> R): List<R> = items.map(transform)

        /** Puts it in place of Embabel's own Asyncer bean. */
        val instead = object : BeanPostProcessor {
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any = if (bean is Asyncer) OnCallersThread else bean
        }
    }

    /**
     * Mail's beans in it: its models, given as the context is made ("mailModels"). Embabel's platform as its
     * AgentPlatformAutoConfiguration has it, less its MCP client and MCP tool groups (QuiteMcpClientAutoConfiguration,
     * ToolGroupsConfiguration), whose MCP SDK Mail leaves out (build.gradle.kts, aiLeftOut).
     */
    @Configuration
    @EnableAutoConfiguration(exclude = [AgentPlatformAutoConfiguration::class])
    @Import(CommonPlatformPropertiesLoader::class, ScanConfiguration::class, AgentPlatformConfiguration::class, EmbeddingTrackingConfiguration::class)
    open class Config {
        @Bean open fun understandInteractive(models: Models) = mailLlm(models, Role.UNDERSTAND, Priority.INTERACTIVE)

        @Bean open fun understandBackground(models: Models) = mailLlm(models, Role.UNDERSTAND, Priority.BACKGROUND)

        @Bean open fun understandInteractiveEach(models: Models) =
            mailLlm(models, Role.UNDERSTAND, Priority.INTERACTIVE, eachLlm(Priority.INTERACTIVE), Propositions::eachGrammar)

        @Bean open fun understandBackgroundEach(models: Models) =
            mailLlm(models, Role.UNDERSTAND, Priority.BACKGROUND, eachLlm(Priority.BACKGROUND), Propositions::eachGrammar)
    }
}
