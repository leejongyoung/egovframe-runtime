package org.egovframe.rte.itl.integration.config;

import jakarta.persistence.EntityManagerFactory;
import org.egovframe.rte.itl.integration.metadata.dao.hibernate.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;

import javax.sql.DataSource;
import java.util.Map;

@Configuration
public class HibernateContextConfig {

    @Bean(name = "dataSource")
    public DataSource dataSource() {
        return new EmbeddedDatabaseBuilder()
                .setType(EmbeddedDatabaseType.HSQL)
                .generateUniqueName(true)
                .build();
    }

    @Bean
    public LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource dataSource) {
        String path = "org/egovframe/rte/itl/integration/metadata/dao/hibernate/";
        LocalContainerEntityManagerFactoryBean factory = new LocalContainerEntityManagerFactoryBean();
        factory.setDataSource(dataSource);
        factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        factory.setPackagesToScan("org.egovframe.rte.itl.integration");
        factory.setMappingResources(
                path + "OrganizationDefinition.hbm.xml",
                path + "SystemDefinition.hbm.xml",
                path + "ServiceDefinition.hbm.xml",
                path + "RecordTypeDefinition.hbm.xml",
                path + "IntegrationDefinition.hbm.xml"
        );
        factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "create-drop"));
        return factory;
    }

    @Bean
    public JpaTransactionManager transactionManager(EntityManagerFactory entityManagerFactory) {
        return new JpaTransactionManager(entityManagerFactory);
    }

    @Bean(name = "hibernateIntegrationDefinitionDao")
    public HibernateIntegrationDefinitionDao hibernateIntegrationDefinitionDao() {
        return new HibernateIntegrationDefinitionDao();
    }

    @Bean(name = "hibernateOrganizationDefinitionDao")
    public HibernateOrganizationDefinitionDao hibernateOrganizationDefinitionDao() {
        return new HibernateOrganizationDefinitionDao();
    }

    @Bean(name = "hibernateRecordTypeDefinitionDao")
    public HibernateRecordTypeDefinitionDao hibernateRecordTypeDefinitionDao() {
        return new HibernateRecordTypeDefinitionDao();
    }

    @Bean(name = "hibernateServiceDefinitionDao")
    public HibernateServiceDefinitionDao hibernateServiceDefinitionDao() {
        return new HibernateServiceDefinitionDao();
    }

    @Bean(name = "hibernateSystemDefinitionDao")
    public HibernateSystemDefinitionDao hibernateSystemDefinitionDao() {
        return new HibernateSystemDefinitionDao();
    }

}
