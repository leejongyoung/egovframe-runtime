package probe.web;

import org.apache.tomcat.util.http.InvalidParameterException;
import org.egovframe.rte.ptl.mvc.bind.exception.EgovRestExceptionHandler;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestController
class FormController {

	@PostMapping(path = "/form", produces = "text/plain;charset=UTF-8")
	String submit(@RequestParam("value") String value) {
		return value;
	}

	/**
	 * Tomcat 11은 해석할 수 없는 파라미터를 버리지 않고 예외로 알린다. 기본 처리기는 이 예외를 500으로 바꾸므로
	 * Tomcat이 정한 4xx 상태를 앱의 하위 클래스에서 유지한다.
	 */
	@RestControllerAdvice(assignableTypes = FormController.class)
	static class Handler extends EgovRestExceptionHandler {

		@ExceptionHandler
		ResponseEntity<ProblemDetail> rejectParameters(InvalidParameterException exception) {
			HttpStatusCode status = HttpStatusCode.valueOf(exception.getErrorCode());
			return standardError(new ErrorResponseException(status), exception);
		}
	}
}
