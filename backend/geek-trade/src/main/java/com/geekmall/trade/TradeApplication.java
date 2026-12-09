package com.geekmall.trade;

import com.geekmall.common.web.ServiceErrorHandler;
import com.geekmall.common.web.ServiceWebConfiguration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.transaction.TransactionManagerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;

@SpringBootApplication
@EnableScheduling
@Import({ServiceWebConfiguration.class, ServiceErrorHandler.class})
public class TradeApplication {
    public static void main(String[] args) { SpringApplication.run(TradeApplication.class, args); }

    @Bean
    TransactionManagerCustomizer<DataSourceTransactionManager> tradeJdbcTransactions() {
        // JdbcTemplate must release the autocommit connection inside checkout's NEVER interceptor.
        return manager -> manager.setTransactionSynchronization(
                AbstractPlatformTransactionManager.SYNCHRONIZATION_ON_ACTUAL_TRANSACTION);
    }
}
