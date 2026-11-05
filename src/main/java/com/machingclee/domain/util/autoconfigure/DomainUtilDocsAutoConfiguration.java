package com.machingclee.domain.util.autoconfigure;

import com.machingclee.domain.util.common.command.AbstractCommandBus;
import com.machingclee.domain.util.common.factory.EntityFactoryService;
import com.machingclee.domain.util.common.factory.EntityGraphService;
import com.machingclee.domain.util.common.factory.ServiceGraphService;
import com.machingclee.domain.util.common.query.DefaultQueryBus;
import com.machingclee.domain.util.controller.DocController;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

import java.util.List;

/**
 * Registers {@link DocController} after write-path glue has been created.
 * <p>
 * {@link DomainUtilAutoConfiguration} runs first (graph services).
 * {@link DomainUtilAuditAutoConfiguration} then creates
 * {@code CustomCommandBus}. {@code @ConditionalOnBean(AbstractCommandBus)}
 * on a bean in the first class cannot see that later invoker, so docs must live
 * in their own auto-config that is ordered after both.
 * <p>
 * A user-declared {@link AbstractCommandBus} is also enough — user beans
 * exist before auto-configuration runs.
 */
@AutoConfiguration(after = {
        DomainUtilAutoConfiguration.class,
        DomainUtilAuditAutoConfiguration.class
})
@ConditionalOnBean(AbstractCommandBus.class)
public class DomainUtilDocsAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public DocController docController(List<AbstractCommandBus> commandBuses,
            ObjectProvider<DefaultQueryBus> queryBusProvider,
            EntityFactoryService entityFactoryService,
            EntityGraphService entityGraphService,
            ServiceGraphService serviceGraphService) {
        return new DocController(commandBuses, queryBusProvider.getIfAvailable(),
                entityFactoryService, entityGraphService, serviceGraphService);
    }
}
