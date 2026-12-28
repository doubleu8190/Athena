package com.athena.graph.config;

import com.athena.config.properties.GraphWorkerProperties;
import com.athena.graph.core.AfterCommitExecutor;
import com.athena.graph.core.StateCodecRegistry;
import com.athena.graph.core.StateUpcaster;
import com.athena.graph.middleware.NodeInterceptorChain;
import com.athena.graph.runtime.DefaultPregelRunner;
import com.athena.graph.runtime.GraphRegistry;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 图引擎核心基础设施 Bean 装配配置，注册状态编解码注册表、图注册表与默认 Pregel 运行器。
 */
@Configuration
public class GraphCoreBeanConfiguration {

    @Bean
    public StateCodecRegistry stateCodecRegistry(
            ObjectProvider<List<StateUpcaster>> upcastersProvider) {
        List<StateUpcaster> upcasters = upcastersProvider.getIfAvailable(List::of);
        return new StateCodecRegistry(upcasters);
    }

    @Bean
    public GraphRegistry graphRegistry() {
        return new GraphRegistry();
    }

    @Bean
    public DefaultPregelRunner defaultPregelRunner(GraphWorkerProperties properties) {
        AfterCommitExecutor afterCommitExecutor = action -> {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(
                        new TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                action.run();
                            }
                        });
                return;
            }
            action.run();
        };
        return new DefaultPregelRunner(properties, NodeInterceptorChain.defaults(), afterCommitExecutor);
    }
}
