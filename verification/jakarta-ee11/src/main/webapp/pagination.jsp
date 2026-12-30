<%@ page contentType="text/plain; charset=UTF-8" session="false" %>
<%@ taglib prefix="ui" uri="http://egovframework.gov/ctl/ui" %>
<jsp:useBean id="pages" class="org.egovframe.rte.ptl.mvc.tags.ui.pagination.PaginationInfo" />
<jsp:setProperty name="pages" property="currentPageNo" value="2" />
<jsp:setProperty name="pages" property="recordCountPerPage" value="10" />
<jsp:setProperty name="pages" property="pageSize" value="5" />
<jsp:setProperty name="pages" property="totalRecordCount" value="21" />
<ui:pagination paginationInfo="${pages}" jsFunction="goToPage" />
