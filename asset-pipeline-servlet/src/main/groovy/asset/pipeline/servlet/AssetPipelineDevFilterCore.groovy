package asset.pipeline.servlet

import asset.pipeline.AssetPaths
import asset.pipeline.AssetPipeline
import jakarta.servlet.*
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse

import java.util.logging.Logger

class AssetPipelineDevFilterCore {

	private final static Logger log = Logger.getLogger(getClass().getName())


	/** The url assets are served under; empty, as it is unless set, serves every url the filter is registered for by its path */
	String mapping = ""
	/** The urls outside the mapping that name an asset, each without its leading slash, as AssetPaths.rootPaths reads them */
	Collection<String> rootPaths = []

	// Read as AssetPaths.rootPaths reads them, so that /favicon.ico names the same asset as favicon.ico
	void setRootPaths(final Collection<String> rootPaths) {
		this.rootPaths = new LinkedHashSet<String>(AssetPaths.rootPaths(rootPaths, null))
	}
	ServletContext servletContext


	void doFilter(final ServletRequest request, final ServletResponse response, final FilterChain chain) throws IOException, ServletException {
		if(request instanceof HttpServletRequest) {
			doFilterHttp(request, response, chain)
		} else {
			chain.doFilter(request, response)
		}
	}

	private void doFilterHttp(final HttpServletRequest request, final HttpServletResponse response, final FilterChain filterChain) {
		final String path = AssetPaths.pathWithinContext(request.requestURI, request.contextPath)
		final AssetPaths.AssetUrl assetUrl = AssetPaths.assetUrl(request.method, path, mapping, rootPaths)
		if(assetUrl == null) {
			// Neither under the mapping nor one of the root paths
			filterChain.doFilter(request, response)
			return
		}
		// A root path with no asset of its own is answered with the first of its stand-ins that has one
		for(final String candidate in assetUrl.candidates) {
			serve(candidate, path, request, response)
			if(response.committed) {
				return
			}
		}
		filterChain.doFilter(request, response)
	}

	// Answers the request with the asset if there is one, and leaves the response as it was if there is not
	private void serve(final String assetPath, final String path, final HttpServletRequest request, final HttpServletResponse response) {
		String fileUri = assetPath
		if(fileUri.startsWith('/')) {
			fileUri = fileUri.substring(1)
		}
		final String format = servletContext.getMimeType(path)

		final byte[] fileContents
		if(request.getParameter('compile') == 'false') {
			fileContents = AssetPipeline.serveUncompiledAsset(fileUri, format, null, request.characterEncoding)
		} else {
			fileContents = AssetPipeline.serveAsset(fileUri, format, null, request.characterEncoding)
		}

		// Null rather than Groovy truth, so an empty file is served rather than taken for a missing one
		if(fileContents != null) {
			response.setHeader("Cache-Control", "no-cache, no-store, must-revalidate"); // HTTP 1.1.
			response.setHeader("Pragma", "no-cache"); // HTTP 1.0.
			response.setDateHeader("Expires", 0); // Proxies.
			response.setContentType(format)
			try {
				response.outputStream << fileContents
				response.flushBuffer()
			} catch(final e) {
				log.fine("File Transfer Aborted (Probably by the user): ${e.getMessage()}")
			}
		}
	}
}
