package probe.web;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import java.io.IOException;
import java.net.HttpCookie;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

class ServletIT {

	private static final String BASE_URL = System.getProperty("probe.url");
	private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

	@Test
	void runsOnTomcat11WithServlet61() throws Exception {
		String runtime = send(request("/runtime"), 200).body();
		assertTrue(runtime.startsWith("Apache Tomcat/11."), runtime);
		assertTrue(runtime.endsWith("; Servlet 6.1"), runtime);
	}

	@Test
	void filtersParametersAndPublishesExpiryOnlyForExistingSessions() throws Exception {
		assertTrue(send(request("/session"), 404).headers().allValues("Set-Cookie").isEmpty());
		String session = save("<b>한글 & \"'</b>");
		HttpResponse<String> response = send(request("/session").header("Cookie", session), 200);
		assertEquals("&lt;b&gt;한글 &amp; &quot;&apos;&lt;/b&gt;", response.body());
		long now = Long.parseLong(cookie(response, "egovLatestServerTime"));
		long expiry = Long.parseLong(cookie(response, "egovExpireSessionTime"));
		assertTrue(now > 0);
		assertEquals(120_000L, expiry - now);
	}

	@Test
	void invalidatingOneSessionLeavesTheOtherIntact() throws Exception {
		String first = save("first");
		String second = save("second");
		assertNotEquals(first, second);
		assertEquals("first", send(request("/session").header("Cookie", first), 200).body());
		send(request("/session").header("Cookie", first).DELETE(), 204);
		HttpResponse<String> invalidated = send(request("/session").header("Cookie", first), 404);
		assertTrue(invalidated.headers().allValues("Set-Cookie").isEmpty());
		assertEquals("second", send(request("/session").header("Cookie", second), 200).body());
	}

	@Test
	void appliesUploadPolicyToEveryPartBeforeBinding() throws Exception {
		String accepted = part("file", "note.txt", "한글!!");
		assertEquals("한글!!", upload(accepted, 200));
		assertEquals("EXTENSION_NOT_ALLOWED", upload(part("file", "note.csv", "한글!!"), 400));
		assertEquals("SIZE_EXCEEDED", upload(part("file", "note.txt", "한글!!!"), 413));
		assertEquals("COUNT_EXCEEDED", upload(accepted + part("extra", "other.txt", "more"), 400));
	}

	@Test
	void reportsUnreadableParametersAsClientErrors() throws Exception {
		// Java의 HTTP 클라이언트는 잘못된 URI를 보내지 못하므로 요청 줄을 직접 씁니다.
		for (String query : List.of("value=%zz", "value=%C3%28", "value=ok&unused=100%")) {
			assertProblem(400, raw("/form?" + query, ""), query);
			assertProblem(400, raw("/form", query), "form " + query);
		}
		assertProblem(413, raw("/form", "value=x&unused=" + "x".repeat(2 * 1024 * 1024)), "2MB");
	}

	@Test
	void acceptsOneThousandFormFieldsAndRejectsTheNext() throws Exception {
		RawResponse accepted = raw("/form", "unused=1&".repeat(999) + "value=last");
		assertEquals(200, accepted.status());
		assertTrue(accepted.text().contains("last"), accepted.text());
		assertProblem(400, raw("/form", "unused=1&".repeat(1000) + "value=last"), "1001 fields");
	}

	@TestFactory
	List<DynamicTest> warViews() {
		if (!Boolean.getBoolean("probe.war")) {
			return List.of();
		}
		return List.of(dynamicTest("Jasper가 전자정부프레임워크 페이징 태그를 렌더링합니다", () -> {
			String page = send(request("/pagination.jsp"), 200).body();
			assertTrue(page.contains("goToPage(1)"), page);
			assertTrue(page.contains("<strong>2</strong>"), page);
			assertTrue(page.contains("goToPage(3)"), page);
			assertFalse(page.contains("goToPage(4)"), page);
		}));
	}

	private record RawResponse(int status, String text) {
	}

	private static void assertProblem(int status, RawResponse response, String request) {
		assertEquals(status, response.status(), request + ": " + response.text());
		assertTrue(response.text().contains("application/problem+json"), response.text());
		assertTrue(response.text().contains("\"status\":" + status), response.text());
	}

	private static RawResponse raw(String path, String form) throws IOException {
		URI base = URI.create(BASE_URL);
		byte[] body = form.getBytes(UTF_8);
		String head = "POST " + base.getRawPath() + path + " HTTP/1.1\r\nHost: " + base.getAuthority()
				+ "\r\nConnection: close\r\nContent-Type: application/x-www-form-urlencoded\r\nContent-Length: "
				+ body.length + "\r\n\r\n";
		try (Socket socket = new Socket(base.getHost(), base.getPort())) {
			socket.setSoTimeout(15_000);
			socket.getOutputStream().write(head.getBytes(UTF_8));
			socket.getOutputStream().write(body);
			String text = new String(socket.getInputStream().readAllBytes(), UTF_8);
			assertTrue(text.startsWith("HTTP/1.1 "), text);
			return new RawResponse(Integer.parseInt(text.substring(9, 12)), text);
		}
	}

	private static String save(String value) throws IOException, InterruptedException {
		HttpRequest.Builder post = request("/session?value=" + URLEncoder.encode(value, UTF_8))
				.POST(BodyPublishers.noBody());
		return "JSESSIONID=" + cookie(send(post, 204), "JSESSIONID");
	}

	private static String cookie(HttpResponse<String> response, String name) {
		return response.headers().allValues("Set-Cookie").stream()
				.flatMap(header -> HttpCookie.parse(header).stream())
				.filter(cookie -> name.equals(cookie.getName())).map(HttpCookie::getValue)
				.findFirst().orElseThrow(() -> new AssertionError("쿠키가 없습니다: " + name));
	}

	private static String part(String field, String filename, String content) {
		return "--probeBoundary\r\nContent-Disposition: form-data; name=\"" + field + "\"; filename=\"" + filename
				+ "\"\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n" + content + "\r\n";
	}

	private static String upload(String parts, int status) throws IOException, InterruptedException {
		return send(request("/upload").header("Content-Type", "multipart/form-data; boundary=probeBoundary")
				.POST(BodyPublishers.ofString(parts + "--probeBoundary--\r\n", UTF_8)), status).body();
	}

	private static HttpRequest.Builder request(String path) {
		return HttpRequest.newBuilder(URI.create(BASE_URL + path)).timeout(Duration.ofSeconds(15));
	}

	private static HttpResponse<String> send(HttpRequest.Builder request, int status) throws IOException, InterruptedException {
		HttpResponse<String> response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString(UTF_8));
		assertEquals(status, response.statusCode(), () -> response.uri() + ": " + response.body());
		return response;
	}
}
