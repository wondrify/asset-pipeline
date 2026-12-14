/*
 * Copyright 2014 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package asset.pipeline

import asset.pipeline.fs.AssetResolver
import asset.pipeline.fs.FileSystemAssetResolver
import asset.pipeline.grails.AssetProcessorService
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockServletContext
import org.springframework.web.context.support.GenericWebApplicationContext
import spock.lang.Specification
import spock.lang.TempDir

/**
 * What the filter does with the urls it is registered for: everything under the mapping, and the
 * exact url of each of grails.assets.rootPaths.
 */
class AssetPipelineFilterSpec extends Specification {

    static final byte[] FAVICON = [0, 0, 1, 0, 1, 0] as byte[]
    static final byte[] LOGO = [(byte) 0x89, 0x50, 0x4E, 0x47] as byte[]
    static final List<String> ROOT_PATHS = ['favicon.ico', 'assets-logo.png', 'apple-touch-icon.png']
    // The names an apple-touch-icon is asked for under, of which an application often has only the first
    static final List<String> TOUCH_ICONS = ['apple-touch-icon.png', 'apple-touch-icon-precomposed.png', 'apple-touch-icon-120x120.png', 'apple-touch-icon-120x120-precomposed.png']
    // The MD5 digests of FAVICON, LOGO and '// lib', which the filter computes for a name without one
    static final String FAVICON_DIGEST = 'b57c04a9215494a2a2d90876aa7aeff8'
    static final String LOGO_DIGEST = '3bdaf5969285188ac756c339f69f5c79'
    static final String LIB_DIGEST = '86b494ec23ebe2d184420bf345b0da90'

    @TempDir
    File root

    GenericWebApplicationContext applicationContext
    AssetPipelineFilter filter
    Collection<AssetResolver> originalResolvers
    Map originalConfig
    Properties originalManifest

    void setup() {
        originalResolvers = AssetPipelineConfigHolder.resolvers
        originalConfig = AssetPipelineConfigHolder.config
        originalManifest = AssetPipelineConfigHolder.manifest
        AssetPipelineConfigHolder.config = [:]
        AssetPipelineConfigHolder.manifest = null
    }

    void cleanup() {
        applicationContext?.close()
        AssetPipelineConfigHolder.unregisterClassLoader('/plugin/')
        AssetPipelineConfigHolder.resolvers = originalResolvers
        AssetPipelineConfigHolder.config = originalConfig
        AssetPipelineConfigHolder.manifest = originalManifest
    }

    void 'in development, root path #uri is served from the root of context #contextPath'() {
        given:
        development()

        when:
        Exchange exchange = request(contextPath, uri)

        then:
        exchange.response.status == 200
        exchange.response.contentAsByteArray == FAVICON
        !exchange.passedOn

        where: 'the context path as the container gives it, encoded and, on Tomcat, with the path parameters of its segment'
        contextPath         | uri
        ''                  | '/favicon.ico'
        '/app'              | '/app/favicon.ico'
        '/my%20app'         | '/my%20app/favicon.ico'
        '/app;jsessionid=a' | '/app;jsessionid=a/favicon.ico'
    }

    void 'in development, #uri under the mapping is served as before'() {
        given:
        development()

        when:
        Exchange exchange = request(contextPath, uri)

        then:
        exchange.response.status == 200
        exchange.response.contentAsByteArray == FAVICON
        !exchange.passedOn

        where:
        contextPath         | uri
        ''                  | '/assets/favicon.ico'
        '/app'              | '/app/assets/favicon.ico'
        '/my%20app'         | '/my%20app/assets/favicon.ico'
        '/app;jsessionid=a' | '/app;jsessionid=a/assets/favicon.ico'
    }

    void 'in development, #uri is read with its slashes as one, as the container mapped it under the mapping'() {
        given: 'no root paths, so only the mapping can serve it'
        development([])

        when:
        Exchange exchange = request('', uri)

        then:
        exchange.response.status == 200
        exchange.response.contentAsByteArray == FAVICON
        !exchange.passedOn

        where: 'java.net.URI read a leading // as the start of an authority, which left /favicon.ico'
        uri << ['//assets/favicon.ico', '/assets//favicon.ico']
    }

    void 'a root path whose name begins with the mapping is not read as an asset under it'() {
        given: 'before, /assets-logo.png was cut to -logo.png as if it were under /assets'
        development()

        when:
        Exchange exchange = request('', '/assets-logo.png')

        then:
        exchange.response.status == 200
        exchange.response.contentAsByteArray == LOGO
    }

    void 'in development, a root path with no asset passes the request on to the application, under context #contextPath'() {
        given: 'apple-touch-icon.png is configured as a root path but has no asset, and the application may answer it itself'
        development()

        when:
        Exchange exchange = request(contextPath, "${contextPath}/apple-touch-icon.png")

        then:
        exchange.passedOn
        !exchange.response.committed
        exchange.response.status == 200

        where:
        contextPath << ['', '/my%20app']
    }

    void 'a url outside the mapping that is not a root path is left to the application, though an asset has its name'() {
        given: 'a filter registered more widely than the mapping and its root paths, as an application may register it'
        development(['apple-touch-icon.png'])

        when:
        Exchange exchange = request('', '/favicon.ico')

        then:
        exchange.passedOn
        !exchange.response.committed
        exchange.response.contentAsByteArray.length == 0
    }

    void 'path parameters, which the container leaves out when it maps a request, do not change the asset #uri names'() {
        given:
        development()

        when:
        Exchange exchange = request(contextPath, uri)

        then:
        exchange.response.status == 200
        exchange.response.contentAsByteArray == FAVICON

        where:
        contextPath | uri
        ''          | '/favicon.ico;jsessionid=0123'
        '/app'      | '/app/assets/favicon.ico;v=1'
    }

    void 'a missing asset under the mapping is still a 404'() {
        given:
        development()

        when:
        Exchange exchange = request('', '/assets/missing.png')

        then:
        exchange.response.status == 404
        !exchange.passedOn
    }

    void 'from a compiled war, root path #uri is served through the manifest and revalidated rather than cached for a year'() {
        given:
        compiled()

        when:
        Exchange exchange = request(contextPath, uri)

        then: 'the digested file, under the name the client asked for'
        exchange.response.status == 200
        exchange.response.contentAsByteArray == FAVICON
        !exchange.passedOn

        and: 'a url without a digest can change content, so it is not cached as if it could not'
        exchange.response.getHeader('Cache-Control') == 'no-cache'
        exchange.response.getHeader('ETag') == '"favicon-0123456789abcdef.ico"'

        where:
        contextPath | uri
        ''          | '/favicon.ico'
        '/app'      | '/app/favicon.ico'
    }

    void 'from a compiled war, the digested url under the mapping is still cached for a year'() {
        given:
        compiled()

        when:
        Exchange exchange = request('', '/assets/favicon-0123456789abcdef.ico')

        then:
        exchange.response.status == 200
        exchange.response.getHeader('Cache-Control') == 'public, max-age=31536000'
    }

    void 'from a war compiled with enableDigests off, #uri is revalidated rather than cached for a year'() {
        given: 'the manifest maps each asset to its own name, as the compiler writes it without digests'
        undigested()

        when:
        Exchange exchange = request('', uri)

        then: 'the url never changes, so its content may: the tag carries the digest of the content, not the name alone'
        exchange.response.status == 200
        exchange.response.contentAsByteArray == FAVICON
        exchange.response.getHeader('Cache-Control') == 'no-cache'
        exchange.response.getHeader('ETag') == "\"favicon-${FAVICON_DIGEST}.ico\""

        where:
        uri << ['/assets/favicon.ico', '/favicon.ico']
    }

    void 'an asset compiled with enableDigests off is answered #status to If-None-Match #ifNoneMatch'() {
        given:
        undigested()

        when:
        Exchange exchange = request('', '/assets/favicon.ico', 'GET', ['If-None-Match': ifNoneMatch])

        then: 'the digest of the content validates it; the name alone, which a browser may hold from before, does not'
        exchange.response.status == status
        exchange.response.contentAsByteArray == body
        exchange.response.getHeader('ETag') == "\"favicon-${FAVICON_DIGEST}.ico\""

        where:
        ifNoneMatch                         | status | body
        "\"favicon-${FAVICON_DIGEST}.ico\"" | 304    | new byte[0]
        '"favicon.ico"'                     | 200    | FAVICON
    }

    void 'after a redeploy with enableDigests off, a browser that holds the old asset is sent the new one'() {
        given: 'the tag a browser kept for the asset as first deployed'
        undigested(FAVICON)
        String held = request('', '/assets/favicon.ico').response.getHeader('ETag')

        when: 'the asset changes at the same url, and the application starts again'
        undigested(LOGO)
        Exchange exchange = request('', '/assets/favicon.ico', 'GET', ['If-None-Match': held])

        then: 'rather than told it has not changed'
        exchange.response.status == 200
        exchange.response.contentAsByteArray == LOGO
        exchange.response.getHeader('ETag') == "\"favicon-${LOGO_DIGEST}.ico\""
    }

    void 'an asset a registered class loader serves under a name without a digest is validated by the digest of its content'() {
        given: 'a class loader registered for /plugin/, whose manifest was compiled with enableDigests off'
        File plugin = new File(root, 'plugin/assets')
        plugin.mkdirs()
        new File(plugin, 'lib.js').text = '// lib'
        new File(plugin, 'manifest.properties').text = 'lib.js=lib.js\n'
        AssetPipelineConfigHolder.registerClassLoader('/plugin/', new URLClassLoader([new File(root, 'plugin').toURI().toURL()] as URL[], null))
        start(ROOT_PATHS)

        when:
        Exchange served = request('', '/assets/plugin/lib.js')
        Exchange unchanged = request('', '/assets/plugin/lib.js', 'GET', ['If-None-Match': "\"lib-${LIB_DIGEST}.js\""])
        Exchange byName = request('', '/assets/plugin/lib.js', 'GET', ['If-None-Match': '"lib.js"'])

        then:
        served.response.status == 200
        served.response.contentAsString == '// lib'
        served.response.getHeader('Cache-Control') == 'no-cache'
        served.response.getHeader('ETag') == "\"lib-${LIB_DIGEST}.js\""
        unchanged.response.status == 304
        unchanged.response.contentAsByteArray.length == 0
        byName.response.status == 200
        byName.response.contentAsString == '// lib'
    }

    void 'from a compiled war, a root path with no asset passes the request on to the application'() {
        given:
        compiled()

        when:
        Exchange exchange = request('', '/apple-touch-icon.png')

        then:
        exchange.passedOn
        !exchange.response.committed
    }

    void 'from a compiled war, a missing root path is remembered once, whatever path parameters each request adds'() {
        given:
        compiled()

        when:
        List<Exchange> exchanges = (1..3).collect { int n -> request('', "/apple-touch-icon.png;x=${n}") }

        then:
        exchanges.every { it.passedOn }
        filter.cache.isMissing('apple-touch-icon.png')
        (1..3).every { int n -> !filter.cache.isMissing("apple-touch-icon.png;x=${n}") }
    }

    /** Assets compiled on request, as in development: images/ flattened, as grails-app/assets is. */
    private void development(List<String> rootPaths = ROOT_PATHS) {
        File images = new File(root, 'images')
        images.mkdirs()
        new File(images, 'favicon.ico').bytes = FAVICON
        new File(images, 'assets-logo.png').bytes = LOGO
        AssetPipelineConfigHolder.resolvers = [new FileSystemAssetResolver('application', root.absolutePath)]
        start(rootPaths)
    }

    void 'in development, #uri with no asset of its own is answered with the apple-touch-icon beside it'() {
        given: 'an application with the one icon, asked for under the other names iOS looks for'
        development(TOUCH_ICONS)
        new File(root, 'images/apple-touch-icon.png').bytes = LOGO

        when:
        Exchange exchange = request('', uri)

        then:
        exchange.response.status == 200
        exchange.response.contentAsByteArray == LOGO
        exchange.response.contentType == 'image/png'
        !exchange.passedOn

        where:
        uri << ['/apple-touch-icon-precomposed.png', '/apple-touch-icon-120x120.png', '/apple-touch-icon-120x120-precomposed.png']
    }

    void 'in development, an apple-touch-icon with an asset of its own is answered with it rather than with a stand-in'() {
        given:
        development(TOUCH_ICONS)
        new File(root, 'images/apple-touch-icon.png').bytes = LOGO
        new File(root, 'images/apple-touch-icon-120x120.png').bytes = FAVICON

        expect: 'its own asset, and for the precomposed name of the same size that one before the plain icon'
        request('', uri).response.contentAsByteArray == FAVICON

        where:
        uri << ['/apple-touch-icon-120x120.png', '/apple-touch-icon-120x120-precomposed.png']
    }

    void 'in development, a root path with neither an asset nor a stand-in that has one passes the request on'() {
        given:
        development(TOUCH_ICONS)

        when:
        Exchange exchange = request('', '/apple-touch-icon-precomposed.png')

        then:
        exchange.passedOn
        !exchange.response.committed
    }

    void 'an asset under the mapping has no stand-in, so a missing apple-touch-icon there is still a 404'() {
        given:
        development(TOUCH_ICONS)
        new File(root, 'images/apple-touch-icon.png').bytes = LOGO

        when:
        Exchange exchange = request('', '/assets/apple-touch-icon-precomposed.png')

        then:
        exchange.response.status == 404
        !exchange.passedOn
    }

    void 'from a compiled war, #uri with no asset of its own is answered with the apple-touch-icon the manifest lists'() {
        given:
        compiled(TOUCH_ICONS)
        new File(root, 'assets/apple-touch-icon-fedcba9876543210.png').bytes = LOGO
        AssetPipelineConfigHolder.manifest.setProperty('apple-touch-icon.png', 'apple-touch-icon-fedcba9876543210.png')

        when:
        Exchange exchange = request('', uri)

        then:
        exchange.response.status == 200
        exchange.response.contentAsByteArray == LOGO
        exchange.response.contentType == 'image/png'
        !exchange.passedOn

        and: 'revalidated against the icon that was sent, as that icon is under its own name'
        exchange.response.getHeader('Cache-Control') == 'no-cache'
        exchange.response.getHeader('ETag') == '"apple-touch-icon-fedcba9876543210.png"'

        and: 'the name without an asset is remembered as missing, so it is looked for once'
        filter.cache.isMissing(uri.substring(1))

        where:
        uri << ['/apple-touch-icon-precomposed.png', '/apple-touch-icon-120x120-precomposed.png']
    }

    void 'from a compiled war, a stand-in is answered 304 to the ETag it was sent with'() {
        given:
        compiled(TOUCH_ICONS)
        new File(root, 'assets/apple-touch-icon-fedcba9876543210.png').bytes = LOGO
        AssetPipelineConfigHolder.manifest.setProperty('apple-touch-icon.png', 'apple-touch-icon-fedcba9876543210.png')

        when:
        Exchange exchange = request('', '/apple-touch-icon-precomposed.png', 'GET', ['If-None-Match': '"apple-touch-icon-fedcba9876543210.png"'])

        then:
        exchange.response.status == 304
        !exchange.passedOn
    }

    void 'from a compiled war, a root path with neither an asset nor a stand-in that has one passes the request on'() {
        given:
        compiled(TOUCH_ICONS)

        when:
        Exchange exchange = request('', '/apple-touch-icon-precomposed.png')

        then:
        exchange.passedOn
        !exchange.response.committed
    }

    /** Assets compiled ahead of time, as in a war: digested files beside a manifest. */
    private void compiled(List<String> rootPaths = ROOT_PATHS) {
        File assets = new File(root, 'assets')
        assets.mkdirs()
        new File(assets, 'favicon-0123456789abcdef.ico').bytes = FAVICON
        new File(assets, 'favicon.ico').bytes = FAVICON
        Properties manifest = new Properties()
        manifest.setProperty('favicon.ico', 'favicon-0123456789abcdef.ico')
        AssetPipelineConfigHolder.manifest = manifest
        start(rootPaths)
    }

    /** Assets compiled ahead of time with enableDigests off: each under its own name, which the manifest maps to itself. */
    private void undigested(byte[] favicon = FAVICON) {
        File assets = new File(root, 'assets')
        assets.mkdirs()
        new File(assets, 'favicon.ico').bytes = favicon
        Properties manifest = new Properties()
        manifest.setProperty('favicon.ico', 'favicon.ico')
        AssetPipelineConfigHolder.manifest = manifest
        start(ROOT_PATHS)
    }

    private void start(List<String> rootPaths) {
        applicationContext?.close() // the one a feature started before, as an application deployed again
        MockServletContext servletContext = new MockServletContext("file:${root.absolutePath}")
        applicationContext = new GenericWebApplicationContext(servletContext)
        applicationContext.registerBean('assetProcessorService', AssetProcessorService)
        applicationContext.refresh()
        filter = new AssetPipelineFilter(applicationContext: applicationContext, servletContext: servletContext, rootPaths: rootPaths)
    }

    void 'root paths given to the filter directly are read as the registrar reads them'() {
        expect: 'as an application that sets the filter up itself may write them'
        new AssetPipelineFilter(rootPaths: ['/favicon.ico', 'favicon.ico', ' apple-touch-icon.png ']).rootPaths as List == ['favicon.ico', 'apple-touch-icon.png']
    }

    void 'from a compiled war, an asset without a digest is sent #cacheControl when grails.assets.immutable is #immutable'() {
        given: 'an asset the manifest gives no digested name, as a webjar whose path carries its version'
        compiled()
        File lib = new File(root, 'assets/webjars/lib/1.0/lib.js')
        lib.parentFile.mkdirs()
        lib.text = '// lib'
        AssetPipelineConfigHolder.config = [immutable: immutable]

        when:
        Exchange exchange = request('', '/assets/webjars/lib/1.0/lib.js')

        then:
        exchange.response.status == 200
        exchange.response.getHeader('Cache-Control') == cacheControl

        where:
        immutable      | cacheControl
        ['webjars/**'] | 'public, max-age=31536000'
        ['vendor/**']  | 'no-cache'
    }

    void 'an immutable pattern that cannot be read stops the filter, and the application, starting'() {
        given:
        AssetPipelineConfigHolder.config = [immutable: ['regex:[']]

        when:
        new AssetPipelineFilter().afterPropertiesSet()

        then:
        IllegalArgumentException e = thrown()
        e.message.contains("immutable pattern 'regex:['")
    }

    void 'a filter the application sets up itself takes its root paths from grails.assets.rootPaths'() {
        given: 'one the registrar did not define, and so did not give them'
        AssetPipelineConfigHolder.config = [rootPaths: ['favicon.ico', '/apple-touch-icon.png']]
        AssetPipelineFilter own = new AssetPipelineFilter()

        when:
        own.afterPropertiesSet()

        then:
        own.rootPaths as List == ['favicon.ico', 'apple-touch-icon.png']
    }

    void 'a filter the application sets up itself serves the default root paths when grails.assets.rootPaths is not set'() {
        given:
        AssetPipelineFilter own = new AssetPipelineFilter()

        when:
        own.afterPropertiesSet()

        then:
        own.rootPaths as List == AssetPaths.DEFAULT_ROOT_PATHS
    }

    void 'a filter serves no asset at the root when it is given no root paths, by #given'() {
        given:
        AssetPipelineConfigHolder.config = config
        AssetPipelineFilter own = new AssetPipelineFilter(properties)

        when:
        own.afterPropertiesSet()

        then: 'an empty list is the application switching the default off, not a setting left out'
        own.rootPaths.empty

        where:
        given                         | config          | properties
        'grails.assets.rootPaths'     | [rootPaths: []] | [:]
        'grails.assets.rootPaths: \'\'' | [rootPaths: ''] | [:]
        'the registrar'               | [:]             | [rootPaths: []]
    }

    void 'in development, a url the container reads as a root path, dot segments and all, is served as that root path'() {
        given:
        development()

        when: 'the container removes the dot segments before it maps the request onto /favicon.ico'
        Exchange exchange = request('', '/assets/a/%2e%2e/%2e%2e/favicon.ico')

        then:
        exchange.response.status == 200
        exchange.response.contentAsByteArray == FAVICON
        !exchange.passedOn
    }

    void 'a #method to a root path is left to the application, which may answer the url itself'() {
        given:
        development()

        when:
        Exchange exchange = request('', '/favicon.ico', method)

        then:
        exchange.passedOn
        !exchange.response.committed

        where:
        method << ['POST', 'PUT', 'DELETE']
    }

    private Exchange request(String contextPath, String uri, String method = 'GET', Map<String, String> headers = [:]) {
        MockHttpServletRequest request = new MockHttpServletRequest(filter.servletContext, method, uri)
        request.contextPath = contextPath
        headers.each { String name, String value -> request.addHeader(name, value) }
        MockHttpServletResponse response = new MockHttpServletResponse()
        MockFilterChain chain = new MockFilterChain()
        filter.doFilter(request, response, chain)
        new Exchange(response: response, passedOn: chain.request != null)
    }

    private static class Exchange {
        MockHttpServletResponse response
        boolean passedOn
    }
}
