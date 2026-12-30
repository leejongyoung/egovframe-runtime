/*
 * Copyright 2009-2026 MOIS(Ministry of the Interior and Safety).
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.egovframe.rte.fdl.security.config;

import org.egovframe.rte.fdl.security.bean.*;
import org.egovframe.rte.fdl.security.secureobject.impl.SecuredObjectDAO;
import org.egovframe.rte.fdl.security.secureobject.impl.SecuredObjectServiceImpl;
import org.egovframe.rte.fdl.security.userdetails.hierarchicalroles.HierarchyStringsFactoryBean;
import org.egovframe.rte.fdl.security.userdetails.jdbc.EgovJdbcUserDetailsManager;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDecisionManager;
import org.springframework.security.access.ConfigAttribute;
import org.springframework.security.access.hierarchicalroles.RoleHierarchy;
import org.springframework.security.access.hierarchicalroles.RoleHierarchyAuthoritiesMapper;
import org.springframework.security.access.hierarchicalroles.RoleHierarchyImpl;
import org.springframework.security.access.vote.AffirmativeBased;
import org.springframework.security.access.vote.AuthenticatedVoter;
import org.springframework.security.access.vote.RoleVoter;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.LdapShaPasswordEncoder;
import org.springframework.security.crypto.password.MessageDigestPasswordEncoder;
import org.springframework.security.crypto.password.NoOpPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.access.intercept.FilterSecurityInterceptor;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.AnyRequestMatcher;
import org.springframework.security.web.util.matcher.MediaTypeRequestMatcher;
import org.springframework.security.web.util.matcher.RegexRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.util.ObjectUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/**
 * egov-security Java Configuration 클래스
 *
 * <p>Desc.: security-config.xml을 대체하는 Java Configuration</p>
 *
 * @author 유지보수
 * @version 5.0
 * @since 2025.06.01
 */
@Configuration
@EnableWebSecurity
public class EgovSecurityConfiguration {

    /** hash 미지정(빈 값) 시 기본 비밀번호 인코더 : BCrypt */
    private static final String DEFAULT_HASH = "bcrypt";

    private static final Logger LOGGER = LoggerFactory.getLogger(EgovSecurityConfiguration.class);

    @Autowired
    private ApplicationContext applicationContext;

    private EgovSecurityConfig securityConfig;

    /**
     * 설정 파일 리더 Bean (Globals.SecurityConfigPath 는 globals.properties, ApplicationContext 를 ResourceLoader 로 전달).
     */
    @Bean
    public EgovSecurityConfigReader egovSecurityConfigReader(
            @Value("${Globals.SecurityConfigPath:}") String securityConfigPath) {
        return new EgovSecurityConfigReader(securityConfigPath, applicationContext);
    }

    @Bean
    public EgovSecurityConfig egovSecurityConfig(
            @Value("${Globals.SecurityConfigPath:}") String securityConfigPath) {
        if (securityConfig == null) {
            EgovSecurityConfigReader reader = new EgovSecurityConfigReader(securityConfigPath, applicationContext);
            securityConfig = reader.readConfig();
        }
        return securityConfig;
    }

    /**
     * permitAll 문자열 CSV → RequestMatcher 리스트로 변환
     * - 정규식(\\A, ^, \\Z, $ 포함)은 RegexRequestMatcher
     * - 그 외의 경로는 PathPatternRequestMatcher로 처리합니다.
     */
    private static List<RequestMatcher> buildPermitAllMatchers(String csv) {
        if (ObjectUtils.isEmpty(csv)) return List.of();
        String[] tokens = csv.split(",");
        List<RequestMatcher> out = new ArrayList<>();
        for (String raw : tokens) {
            String p = raw.trim();
            if (p.isEmpty()) continue;
            if (p.startsWith("\\A") || p.startsWith("^") || p.contains("\\Z") || p.contains("$")) {
                out.add(new RegexRequestMatcher(p, null));
            } else {
                out.add(PathPatternRequestMatcher.pathPattern(p));
            }
        }
        return out;
    }

    @Bean
    public PasswordEncoder passwordEncoder(EgovSecurityConfig securityConfig) {
        String rawHash = securityConfig != null ? securityConfig.getHash() : null;
        String securityHash = (rawHash == null || rawHash.trim().isEmpty()) ? DEFAULT_HASH : rawHash.trim().toLowerCase(Locale.ROOT);
        boolean securityHashBase64 = securityConfig != null && securityConfig.isHashBase64();
        switch (securityHash) {
            case "bcrypt":
                return new BCryptPasswordEncoder();
            case "plaintext":
            case "noop":
                return NoOpPasswordEncoder.getInstance();
            case "eccp":
            case "egov-sha256":
                return new EgovIdSaltSha256PasswordEncoder();
            case "ldap":
                return new LdapShaPasswordEncoder();
            case "md5":
                MessageDigestPasswordEncoder md5Encoder = new MessageDigestPasswordEncoder("MD5");
                md5Encoder.setEncodeHashAsBase64(securityHashBase64);
                return md5Encoder;
            default:
                if (securityHash.startsWith("sha")) {
                    String algorithm = securityHash.replace("-", "").toUpperCase(Locale.ROOT);
                    if ("SHA".equals(algorithm)) algorithm = "SHA-256"; // "sha" 입력 시 기본값 설정
                    MessageDigestPasswordEncoder shaEncoder = new MessageDigestPasswordEncoder(algorithm);
                    shaEncoder.setEncodeHashAsBase64(securityHashBase64);
                    return shaEncoder;
                }

                return new BCryptPasswordEncoder();
        }
    }

    @Bean
    public DataSourceFactoryBean securityDataSourceFactoryBean(EgovSecurityConfig securityConfig) {
        return new DataSourceFactoryBean(securityConfig);
    }

    @Bean
    public AuthenticationManager authenticationManager(EgovSecurityConfig securityConfig, PasswordEncoder passwordEncoder) {
        EgovJdbcUserDetailsManager users = jdbcUserService(securityConfig);
        DaoAuthenticationProvider provider;
        if (passwordEncoder instanceof EgovIdSaltSha256PasswordEncoder idSaltEncoder) {
            provider = new EgovDaoAuthenticationProvider(users, idSaltEncoder);
        } else {
            provider = new DaoAuthenticationProvider(users);
            provider.setPasswordEncoder(passwordEncoder);
        }
        provider.setAuthoritiesMapper(new RoleHierarchyAuthoritiesMapper(roleHierarchy(securityConfig)));

        return new ProviderManager(provider);
    }

    /**
     * UserDetailsService(User, Authority)
     */
    @Bean
    public EgovJdbcUserDetailsManager jdbcUserService(EgovSecurityConfig securityConfig) {
        EgovJdbcUserDetailsManager service = new EgovJdbcUserDetailsManager();
        service.setDataSource(securityDataSourceFactoryBean(securityConfig).getObject());
        service.setUsersByUsernameQuery(usersQueryFactoryBean(securityConfig).getObject());
        service.setAuthoritiesByUsernameQuery(authoritiesQueryFactoryBean(securityConfig).getObject());
        service.setMapClass(mapClassFactoryBean(securityConfig).getObject());
        service.setRoleHierarchy(roleHierarchy(securityConfig));
        return service;
    }

    @Bean
    public UsersQueryFactoryBean usersQueryFactoryBean(EgovSecurityConfig securityConfig) {
        return new UsersQueryFactoryBean(securityConfig);
    }

    @Bean
    public AuthoritiesQueryFactoryBean authoritiesQueryFactoryBean(EgovSecurityConfig securityConfig) {
        return new AuthoritiesQueryFactoryBean(securityConfig);
    }

    @Bean
    public MapClassFactoryBean mapClassFactoryBean(EgovSecurityConfig securityConfig) {
        MapClassFactoryBean bean = new MapClassFactoryBean(securityConfig);
        bean.setDefaultMapClass("org.egovframe.rte.fdl.security.userdetails.DefaultMapUserDetailsMapping");
        return bean;
    }

    /**
     * Role Hierarchy.
     * null 반환 없음 (sqlHierarchicalRoles 미설정 시 기본값 "ROLE_ADMIN > ROLE_USER > ROLE_ANONYMOUS").
     */
    @Bean
    public RoleHierarchy roleHierarchy(EgovSecurityConfig securityConfig) {
        return RoleHierarchyImpl.fromHierarchy(hierarchyStrings(securityConfig));
    }

    @Bean
    public String hierarchyStrings(EgovSecurityConfig securityConfig) {
        HierarchyStringsFactoryBean bean = new HierarchyStringsFactoryBean(securityConfig);
        bean.setSecuredObjectService(securedObjectService(securityConfig));
        return bean.getObject();
    }

    @Bean
    public SecuredObjectServiceImpl securedObjectService(EgovSecurityConfig securityConfig) {
        SecuredObjectServiceImpl service = new SecuredObjectServiceImpl(securityConfig);
        service.setSecuredObjectDAO(securedObjectDAO(securityConfig));
        return service;
    }

    @Bean
    public SecuredObjectDAO securedObjectDAO(EgovSecurityConfig securityConfig) {
        SecuredObjectDAO dao = new SecuredObjectDAO(securityConfig);
        dao.setDataSource(securityDataSourceFactoryBean(securityConfig).getObject());
        return dao;
    }

    @Bean
    public UrlResourcesMapFactoryBean requestMap(EgovSecurityConfig securityConfig) {
        UrlResourcesMapFactoryBean map = new UrlResourcesMapFactoryBean();
        map.setSecuredObjectService(securedObjectService(securityConfig));
        UrlResourcesMapFactoryBean resultMap = map;
        EgovSecurityMetadataCache.setRequestMap(resultMap.getObject());
        return resultMap;
    }

    @Bean
    public UsernamePasswordAuthenticationFilter usernamePasswordAuthenticationFilter(AuthenticationManager authenticationManager) {
        return new UsernamePasswordAuthenticationFilter(authenticationManager);
    }

    @Bean
    public EgovLoginFailHandler egovLoginFailHandler(EgovSecurityConfig securityConfig) {
        return new EgovLoginFailHandler(securityConfig);
    }

    @Bean
    public RequestMatcherTypeFactoryBean requestMatcherTypeFactoryBean(EgovSecurityConfig securityConfig) {
        return new RequestMatcherTypeFactoryBean(securityConfig);
    }

    @Bean
    public EgovAccessDeniedHandler egovAccessDeniedHandler(EgovSecurityConfig securityConfig) {
        return new EgovAccessDeniedHandler(securityConfig);
    }

    @Bean
    public LoginUrlAuthenticationEntryPoint loginUrlAuthenticationEntryPoint(EgovSecurityConfig securityConfig) {
        return new LoginUrlAuthenticationEntryPoint(securityConfig.getLoginUrl());
    }

    @Bean
    public EgovReloadableFilterInvocationSecurityMetadataSource databaseSecurityMetadataSource(EgovSecurityConfig securityConfig) {
        LinkedHashMap<RequestMatcher, Collection<ConfigAttribute>> rules = new LinkedHashMap<>(requestMap(securityConfig).getObject());
        EgovReloadableFilterInvocationSecurityMetadataSource source = new EgovReloadableFilterInvocationSecurityMetadataSource(rules);
        source.setSecuredObjectService(securedObjectService(securityConfig));
        return source;
    }

    /**
     * URL-권한 매핑을 요청 시점에 databaseSecurityMetadataSource에서 조회하여 판단.
     * reload() 호출 시 반영되도록 FilterSecurityInterceptor 사용.
     */
    @Bean
    public AccessDecisionManager accessDecisionManager() {
        return new AffirmativeBased(List.of(new RoleVoter(), new AuthenticatedVoter()));
    }

    @Bean
    public FilterSecurityInterceptor filterSecurityInterceptor(AuthenticationManager authManager, EgovSecurityConfig securityConfig) {
        FilterSecurityInterceptor interceptor = new FilterSecurityInterceptor();
        interceptor.setAuthenticationManager(authManager);
        interceptor.setAccessDecisionManager(accessDecisionManager());
        interceptor.setSecurityMetadataSource(databaseSecurityMetadataSource(securityConfig));
        return interceptor;
    }

    @Bean
    public SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    /**
     * SecurityFilterChain
     * URL-권한 매핑은 FilterSecurityInterceptor(databaseSecurityMetadataSource)에서 요청 시점에 조회하므로
     * reload() 호출 시 즉시 반영됨.
     */
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, AuthenticationManager authManager,
                                                   SecurityContextRepository securityContextRepository, FilterSecurityInterceptor filterSecurityInterceptor,
                                                   UsernamePasswordAuthenticationFilter usernamePasswordAuthenticationFilter,
                                                   EgovSecurityConfig securityConfig) throws Exception {

        // 익명사용자 활성화
        http.anonymous(Customizer.withDefaults());

        // DB 권한 검사를 먼저 통과한 요청에만 공개 경로와 인증 규칙을 적용합니다.
        List<RequestMatcher> permitAll = buildPermitAllMatchers(securityConfig.getPermitAllList());
        http.authorizeHttpRequests(auth -> {
            if (!permitAll.isEmpty()) {
                auth.requestMatchers(permitAll.toArray(new RequestMatcher[0])).permitAll();
            }
            auth.anyRequest().authenticated();
        });

        // URL-권한 매핑을 요청 시점에 조회하도록 AuthorizationFilter 이전에 배치 (reload() 시 즉시 반영)
        http.addFilterBefore(filterSecurityInterceptor, AuthorizationFilter.class);

        http.securityContext(sc -> sc.securityContextRepository(securityContextRepository));

        // 인증/세션/로그인/로그아웃
        http.authenticationManager(authManager);

        http.formLogin(form -> form
                .loginPage(securityConfig.getLoginUrl())
                .loginProcessingUrl(securityConfig.getLoginProcessUrl())
                .defaultSuccessUrl(securityConfig.getDefaultTargetUrl(), securityConfig.isAlwaysUseDefaultTargetUrl())
                .failureUrl(securityConfig.getLoginFailureUrl())
                .permitAll()
        );

        http.logout(logout -> logout
                .logoutUrl(securityConfig.getLogoutUrl())
                .logoutSuccessUrl(securityConfig.getLogoutSuccessUrl())
                .permitAll()
        );

        if (!securityConfig.isCsrf()) {
            http.csrf(AbstractHttpConfigurer::disable);
        } else {
            http.csrf(Customizer.withDefaults());
        }

        // 세션 동시접속 제어
        int maxSessions = Math.max(securityConfig.getConcurrentMaxSessons(), 1);
        http.sessionManagement(session -> session
                .sessionConcurrency(concurrency -> {
                    concurrency.maximumSessions(maxSessions);
                    if (!ObjectUtils.isEmpty(securityConfig.getConcurrentExpiredUrl())) {
                        concurrency.expiredUrl(securityConfig.getConcurrentExpiredUrl());
                    }
                    concurrency.maxSessionsPreventsLogin(securityConfig.isErrorIfMaximumExceeded());
                })
        );

        // 예외 처리/헤더
        MediaTypeRequestMatcher json = new MediaTypeRequestMatcher(MediaType.APPLICATION_JSON);
        json.setIgnoredMediaTypes(Set.of(MediaType.ALL));
        http.exceptionHandling(exceptions -> exceptions
                .defaultAuthenticationEntryPointFor(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED), json)
                .defaultAuthenticationEntryPointFor(loginUrlAuthenticationEntryPoint(securityConfig), AnyRequestMatcher.INSTANCE)
                .accessDeniedHandler(egovAccessDeniedHandler(securityConfig)));

        http.headers(headers -> {

            // X-Content-Type-Options
            if (securityConfig.isSniff()) {
                headers.contentTypeOptions(Customizer.withDefaults());
            } else {
                headers.contentTypeOptions(HeadersConfigurer.ContentTypeOptionsConfig::disable);
            }

            // X-Frame-Options
            String xfo = securityConfig.getXframeOptions();
            if (!ObjectUtils.isEmpty(xfo)) {
                switch (xfo.trim().toUpperCase(Locale.ROOT)) {
                    case "SAMEORIGIN" -> headers.frameOptions(HeadersConfigurer.FrameOptionsConfig::sameOrigin);
                    case "DISABLE" -> headers.frameOptions(HeadersConfigurer.FrameOptionsConfig::disable);
                    default -> headers.frameOptions(HeadersConfigurer.FrameOptionsConfig::deny);
                }
            }

            // X-XSS-Protection(최신 브라우저에선 의미 적음)
            if (securityConfig.isXssProtection()) {
                headers.xssProtection(Customizer.withDefaults()); // enable
            } else {
                headers.xssProtection(HeadersConfigurer.XXssConfig::disable);
            }

            // Cache-Control (주의: cacheControl=true는 보호 헤더를 "비활성화"한다 - 이름과 반대 동작)
            if (securityConfig.isCacheControl()) {
                LOGGER.warn("cacheControl=true - this DISABLES the protective Cache-Control/Pragma/Expires " +
                        "response headers (the property name is misleading). Sensitive pages may be cached by " +
                        "browsers/proxies. Leave cacheControl unset or false (default) to keep these headers enabled.");
                headers.cacheControl(HeadersConfigurer.CacheControlConfig::disable);
            } else {
                headers.cacheControl(Customizer.withDefaults()); // enable
            }

        });

        http.addFilterBefore(usernamePasswordAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

}
