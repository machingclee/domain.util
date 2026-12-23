package com.machingclee.domain.util.autoconfigure;

import com.machingclee.domain.util.common.command.AbstractCommandBus;
import com.machingclee.domain.util.common.command.CustomCommandBus;
import com.machingclee.domain.util.common.event.SpringDomainEventDispatcher;
import com.machingclee.domain.util.common.interfaces.AuditEvent;
import com.machingclee.domain.util.common.interfaces.AuditEventRepository;
import com.machingclee.domain.util.common.interfaces.Command;
import com.machingclee.domain.util.common.interfaces.CommandAuditorPort;
import com.machingclee.domain.util.common.interfaces.CommandHandler;
import com.machingclee.domain.util.common.interfaces.CommandBus;
import com.machingclee.domain.util.controller.DocController;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.lang.reflect.Proxy;

import static org.assertj.core.api.Assertions.assertThat;

class DomainUtilDocsAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DomainUtilAutoConfiguration.class,
                    DomainUtilAuditAutoConfiguration.class,
                    DomainUtilDocsAutoConfiguration.class));

    @Test
    void doesNotCreateDocControllerWithoutInvoker() {
        runner.withUserConfiguration(TransactionManagerConfig.class)
                .run(context -> assertThat(context).doesNotHaveBean(DocController.class));
    }

    @Test
    void createsDocControllerWhenAuditAutoConfigCreatesInvoker() {
        runner.withUserConfiguration(TransactionManagerConfig.class, SingleRepoConfig.class)
                .run(context -> {
                    assertThat(context).hasSingleBean(CustomCommandBus.class);
                    assertThat(context).hasSingleBean(DocController.class);
                });
    }

    @Test
    void createsDocControllerWhenUserDeclaresAbstractCommandBus() {
        runner.withUserConfiguration(TransactionManagerConfig.class, UserInvokerConfig.class)
                .run(context -> {
                    assertThat(context).doesNotHaveBean(CustomCommandBus.class);
                    assertThat(context).hasSingleBean(AbstractCommandBus.class);
                    assertThat(context).hasSingleBean(DocController.class);
                });
    }

    @Test
    void doesNotCreateDocControllerForNonAbstractCommandBus() {
        runner.withUserConfiguration(
                        TransactionManagerConfig.class,
                        SingleRepoConfig.class,
                        InterfaceOnlyInvokerConfig.class)
                .run(context -> {
                    assertThat(context).hasSingleBean(CommandBus.class);
                    assertThat(context).doesNotHaveBean(AbstractCommandBus.class);
                    assertThat(context).doesNotHaveBean(DocController.class);
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class TransactionManagerConfig {
        @Bean
        PlatformTransactionManager transactionManager() {
            return new AbstractPlatformTransactionManager() {
                @Override
                protected Object doGetTransaction() throws TransactionException {
                    return new Object();
                }

                @Override
                protected void doBegin(Object transaction, TransactionDefinition definition)
                        throws TransactionException {
                }

                @Override
                protected void doCommit(DefaultTransactionStatus status) throws TransactionException {
                }

                @Override
                protected void doRollback(DefaultTransactionStatus status) throws TransactionException {
                }
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class SingleRepoConfig {
        @Bean
        SampleEventRepository sampleEventRepository() {
            return proxy(SampleEventRepository.class);
        }
    }

    /**
     * Manual override path: user subclasses {@link AbstractCommandBus}
     * instead of relying on {@link CustomCommandBus} auto-config.
     */
    @Configuration(proxyBeanMethods = false)
    static class UserInvokerConfig {
        @Bean
        AbstractCommandBus<SampleEvent> commandBus(
                ApplicationContext context,
                PlatformTransactionManager transactionManager
        ) {
            SampleEventRepository repo = proxy(SampleEventRepository.class);
            return new AbstractCommandBus<SampleEvent>(
                    context,
                    new SpringDomainEventDispatcher(context),
                    transactionManager,
                    new CommandAuditorPort<SampleEvent>() {
                        @Override
                        public <T> SampleEvent logCommandInTransaction(T command, String requestId) {
                            return new SampleEvent();
                        }

                        @Override
                        public <T> SampleEvent logEventInTransaction(T event, String requestId) {
                            return new SampleEvent();
                        }

                        @Override
                        public void logSuccess(int eventId) {
                        }

                        @Override
                        public void logFailure(int eventId, String error) {
                        }
                    },
                    repo
            ) {
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class InterfaceOnlyInvokerConfig {
        static final CommandBus MARKER = new CommandBus() {
            @Override
            public <T extends Command<R>, R> R send(CommandHandler<T, R> handler, T command) {
                return null;
            }

            @Override
            public <R> R send(Command<R> command) {
                return null;
            }

            @Override
            public <R> R send(Command<R> command, String requestId) {
                return null;
            }

            @Override
            public com.machingclee.domain.util.common.dto.FlowResponseDTO getFlow() {
                return null;
            }
        };

        @Bean
        CommandBus commandBus() {
            return MARKER;
        }
    }

    public static class SampleEvent implements AuditEvent {
        @Override
        public Integer getId() {
            return 1;
        }

        @Override
        public Boolean getSuccess() {
            return true;
        }

        @Override
        public String getRequestId() {
            return null;
        }

        @Override
        public String getEventType() {
            return null;
        }

        @Override
        public String getFailureReason() {
            return null;
        }

        @Override
        public void setCreatedAt(Double createdAt) {
        }

        @Override
        public void setEventType(String eventType) {
        }

        @Override
        public void setPayload(String payload) {
        }

        @Override
        public void setRequestUserEmail(String requestUserEmail) {
        }

        @Override
        public void setRequestId(String requestId) {
        }

        @Override
        public void setSuccess(Boolean success) {
        }

        @Override
        public void setFailureReason(String failureReason) {
        }

        @Override
        public void setEventOrder(Integer order) {
        }
    }

    public interface SampleEventRepository extends AuditEventRepository<SampleEvent> {
    }

    @SuppressWarnings("unchecked")
    private static <T extends AuditEventRepository<?>> T proxy(Class<T> type) {
        return (T) Proxy.newProxyInstance(
                type.getClassLoader(),
                new Class<?>[]{type},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (method.getName()) {
                            case "toString" -> "proxy:" + type.getSimpleName();
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == args[0];
                            default -> null;
                        };
                    }
                    return null;
                });
    }
}
