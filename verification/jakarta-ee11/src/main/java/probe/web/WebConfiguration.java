package probe.web;

import org.egovframe.rte.fdl.filehandling.upload.EgovUploadPolicy;
import org.egovframe.rte.ptl.mvc.filter.HTMLTagFilter;
import org.egovframe.rte.ptl.mvc.session.EgovSessionExpiryCookieFilter;
import org.egovframe.rte.ptl.mvc.upload.EgovValidatingMultipartResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class WebConfiguration {

	@Bean
	HTMLTagFilter htmlTagFilter() {
		return new HTMLTagFilter();
	}

	@Bean
	EgovSessionExpiryCookieFilter sessionExpiryCookieFilter() {
		return new EgovSessionExpiryCookieFilter();
	}

	@Bean
	EgovValidatingMultipartResolver multipartResolver() {
		EgovUploadPolicy policy = EgovUploadPolicy.builder()
				.allowExtensions("txt").maxFileSize(8).maxFileCount(1).build();
		return new EgovValidatingMultipartResolver(policy);
	}
}
