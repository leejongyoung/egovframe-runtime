package probe.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping(produces = "text/plain;charset=UTF-8")
class ServletController {

	@GetMapping("/runtime")
	String runtime(HttpServletRequest request) {
		ServletContext context = request.getServletContext();
		return context.getServerInfo() + "; Servlet " + context.getMajorVersion() + "." + context.getMinorVersion();
	}

	@PostMapping("/session")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void save(@RequestParam("value") String value, HttpSession session) {
		session.setMaxInactiveInterval(120);
		session.setAttribute("value", value);
	}

	@GetMapping("/session")
	ResponseEntity<String> load(HttpServletRequest request) {
		HttpSession session = request.getSession(false);
		return ResponseEntity.ofNullable(session == null ? null : (String) session.getAttribute("value"));
	}

	@DeleteMapping("/session")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void invalidate(HttpServletRequest request) {
		HttpSession session = request.getSession(false);
		if (session != null) {
			session.invalidate();
		}
	}

	@PostMapping(path = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	String upload(@RequestParam("file") MultipartFile file) throws IOException {
		return new String(file.getBytes(), StandardCharsets.UTF_8);
	}
}
