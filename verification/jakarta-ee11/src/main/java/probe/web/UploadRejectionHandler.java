package probe.web;

import org.egovframe.rte.fdl.filehandling.upload.EgovUploadPolicy;
import org.egovframe.rte.fdl.filehandling.upload.EgovUploadRejectedException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class UploadRejectionHandler {

	@ExceptionHandler
	ResponseEntity<String> reject(EgovUploadRejectedException exception) {
		EgovUploadPolicy.Reason reason = exception.getReason();
		return ResponseEntity.status(reason == EgovUploadPolicy.Reason.SIZE_EXCEEDED ? 413 : 400)
				.body(reason.name());
	}
}
