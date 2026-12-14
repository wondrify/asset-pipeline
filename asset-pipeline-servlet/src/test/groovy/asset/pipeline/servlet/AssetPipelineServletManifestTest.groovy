package asset.pipeline.servlet

import asset.pipeline.AssetPipelineConfigHolder
import jakarta.servlet.DispatcherType
import org.apache.http.HttpResponse
import org.apache.http.client.fluent.Request
import org.apache.http.util.EntityUtils
import org.eclipse.jetty.ee11.servlet.FilterHolder
import org.eclipse.jetty.ee11.webapp.WebAppContext
import org.eclipse.jetty.server.Server
import org.eclipse.jetty.server.ServerConnector
import org.eclipse.jetty.util.resource.ResourceFactory
import org.junit.AfterClass
import org.junit.BeforeClass
import org.junit.Test

import static org.junit.Assert.assertEquals
import static org.junit.Assert.assertNotNull

/**
 * The production filter serving a compiled application through its manifest, registered the way Spring Boot
 * registers it: for the mapping and for the exact url of a root path. A url without a digest in its name can
 * change content, so only the digested url may be cached for a year.
 */
class AssetPipelineServletManifestTest {
    private static final String CSS = """body { font-family: "Comic Sans", sans-serif; }"""
    private static final String DIGESTED = 'test-0123456789abcdef.css'
    private static final String TOUCH_ICON = 'apple-touch-icon-fedcba9876543210.png'
    /** The tag of plain.css, which the manifest maps to itself as the compiler writes it with enableDigests off: the digest of fixtures/test.css */
    private static final String PLAIN_ETAG = '"plain-df1c8fa6ba62e00edd26c0d5c79f3290.css"'

    private static Server server
    private static int port
    private static Properties originalManifest

    @BeforeClass
    static void startServer() {
        originalManifest = AssetPipelineConfigHolder.manifest
        Properties manifest = new Properties()
        manifest.setProperty('test.css', DIGESTED)
        manifest.setProperty('plain.css', 'plain.css')
        manifest.setProperty('apple-touch-icon.png', TOUCH_ICON)
        AssetPipelineConfigHolder.manifest = manifest

        AssetPipelineFilter filter = new AssetPipelineFilter()
        filter.mapping = 'assets'
        filter.rootPaths = ['test.css', 'apple-touch-icon-precomposed.png']
        filter.assetPipelineServletResourceRepository = new AssetPipelineServletResourceRepository() {
            @Override
            AssetPipelineServletResource getResource(String path) {
                return path in [DIGESTED, 'plain.css', TOUCH_ICON] ? new FixtureResource('fixtures/test.css') : null
            }

            @Override
            AssetPipelineServletResource getGzippedResource(String path) {
                return null
            }
        }

        WebAppContext context = new WebAppContext()
        context.setBaseResource(ResourceFactory.of(context).newResource(new File('src/test/resources/web-app').absoluteFile.toPath()))
        context.setContextPath('/')
        FilterHolder holder = new FilterHolder(filter)
        ['/assets/*', '/test.css', '/apple-touch-icon-precomposed.png'].each { String pattern ->
            context.addFilter(holder, pattern, EnumSet.of(DispatcherType.REQUEST))
        }

        server = new Server(0)
        server.setHandler(context)
        server.start()
        port = ((ServerConnector)server.getConnectors()[0]).getLocalPort()
    }

    @AfterClass
    static void stopServer() {
        AssetPipelineConfigHolder.manifest = originalManifest
        server.stop()
    }

    @Test
    void testRootPathIsRevalidatedRatherThanCachedForAYear() {
        assertServed('/test.css', 'no-cache')
    }

    @Test
    void testRootPathWithNoAssetIsAnsweredWithItsStandInAndValidatedAsThatAsset() {
        // The manifest lists apple-touch-icon.png alone, whose digested name the ETag carries
        assertServed('/apple-touch-icon-precomposed.png', 'no-cache', "\"${TOUCH_ICON}\"")
        HttpResponse res = Request.Get("http://localhost:${port}/apple-touch-icon-precomposed.png").setHeader('If-None-Match', "\"${TOUCH_ICON}\"").execute().returnResponse()
        assertEquals(304, res.statusLine.statusCode)
    }

    @Test
    void testUndigestedUrlUnderTheMappingIsRevalidatedRatherThanCachedForAYear() {
        assertServed('/assets/test.css', 'no-cache')
    }

    @Test
    void testDigestedUrlIsCachedForAYear() {
        assertServed("/assets/${DIGESTED}", 'public, max-age=31536000')
    }

    @Test
    void testRootPathAnswersARevalidationWithNotModified() {
        HttpResponse res = Request.Get("http://localhost:${port}/test.css").setHeader('If-None-Match', "\"${DIGESTED}\"").execute().returnResponse()
        assertEquals(304, res.statusLine.statusCode)
    }

    @Test
    void testRootPathKeepsItsCacheHeadersWhenNotModified() {
        assertRevalidated('/test.css', 'no-cache')
    }

    @Test
    void testUndigestedUrlKeepsItsCacheHeadersWhenNotModified() {
        assertRevalidated('/assets/test.css', 'no-cache')
    }

    @Test
    void testUrlCompiledWithoutDigestsIsValidatedByTheDigestOfItsContent() {
        assertServed('/assets/plain.css', 'no-cache', PLAIN_ETAG)
        assertEquals(304, Request.Get("http://localhost:${port}/assets/plain.css").setHeader('If-None-Match', PLAIN_ETAG).execute().returnResponse().statusLine.statusCode)
        // The name alone, which a browser may hold from before the asset changed, no longer matches
        assertEquals(200, Request.Get("http://localhost:${port}/assets/plain.css").setHeader('If-None-Match', '"plain.css"').execute().returnResponse().statusLine.statusCode)
    }

    @Test
    void testUrlCompiledWithoutDigestsKeepsItsCacheHeadersWhenNotModified() {
        assertRevalidated('/assets/plain.css', 'no-cache')
    }

    @Test
    void testDigestedUrlKeepsItsCacheHeadersWhenNotModified() {
        assertRevalidated("/assets/${DIGESTED}", 'public, max-age=31536000')
    }

    private static void assertServed(String uri, String cacheControl, String etag = "\"${DIGESTED}\"") {
        HttpResponse res = Request.Get("http://localhost:${port}${uri}").execute().returnResponse()
        assertEquals(uri, 200, res.statusLine.statusCode)
        assertEquals(uri, CSS, EntityUtils.toString(res.getEntity()).trim())
        assertEquals(uri, cacheControl, res.getFirstHeader('Cache-Control')?.value)
        assertEquals(uri, etag.toString(), res.getFirstHeader('ETag')?.value)
    }

    // A 304 for either validator carries the headers the 200 did. HttpClient reads no body for a 304, so the
    // Grails filter's spec is the one that checks none is written.
    private static void assertRevalidated(String uri, String cacheControl) {
        HttpResponse full = Request.Get("http://localhost:${port}${uri}").execute().returnResponse()
        assertEquals(uri, 200, full.statusLine.statusCode)
        EntityUtils.consume(full.entity)
        Map<String, String> headers = ['ETag', 'Last-Modified', 'Vary', 'Cache-Control'].collectEntries { String name ->
            String value = full.getFirstHeader(name)?.value
            assertNotNull("${uri}: ${name}", value)
            [(name): value]
        }
        assertEquals(uri, cacheControl, headers['Cache-Control'])
        assertEquals(uri, 'Accept-Encoding', headers['Vary'])

        Map<String, String> validators = ['If-None-Match': headers['ETag'], 'If-Modified-Since': headers['Last-Modified']]
        validators.each { String name, String value ->
            HttpResponse notModified = Request.Get("http://localhost:${port}${uri}").setHeader(name, value).execute().returnResponse()
            assertEquals("${uri} with ${name}", 304, notModified.statusLine.statusCode)
            headers.each { String header, String expected ->
                assertEquals("${uri} with ${name}: ${header}", expected, notModified.getFirstHeader(header)?.value)
            }
        }
    }

    private static final class FixtureResource implements AssetPipelineServletResource {
        private final File file

        FixtureResource(String path) {
            file = new File(FixtureResource.classLoader.getResource(path).toURI())
        }

        @Override
        Long getLastModified() {
            return file.lastModified()
        }

        @Override
        InputStream getInputStream() {
            return new FileInputStream(file)
        }
    }
}
