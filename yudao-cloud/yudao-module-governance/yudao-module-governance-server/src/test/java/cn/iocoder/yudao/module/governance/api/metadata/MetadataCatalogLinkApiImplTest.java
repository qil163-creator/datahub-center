package cn.iocoder.yudao.module.governance.api.metadata;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.security.core.rpc.VerifiedServicePeerResolver;
import cn.iocoder.yudao.framework.test.core.ut.BaseMockitoUnitTest;
import cn.iocoder.yudao.module.governance.api.metadata.dto.MetadataCatalogLinkCommandDTO;
import cn.iocoder.yudao.module.governance.api.metadata.dto.MetadataCatalogLinkResultDTO;
import cn.iocoder.yudao.module.governance.framework.security.StandardTermRpcFilter;
import cn.iocoder.yudao.module.governance.framework.security.StandardTermRpcProperties;
import cn.iocoder.yudao.module.governance.framework.security.config.MetadataCatalogLinkRpcConfiguration;
import cn.iocoder.yudao.module.governance.service.metadata.MetaCatalogLinkService;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.security.cert.X509Certificate;
import java.util.Map;
import java.util.Set;

import static cn.iocoder.yudao.framework.common.exception.enums.GlobalErrorCodeConstants.UNAUTHORIZED;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MetadataCatalogLinkApiImplTest extends BaseMockitoUnitTest {

    private static final MetadataCatalogLinkCommandDTO COMMAND =
            new MetadataCatalogLinkCommandDTO("qa-operation", "qa-catalog", 1L, 1L, true);

    @Mock
    private MetaCatalogLinkService catalogLinkService;
    @InjectMocks
    private MetadataCatalogLinkApiImpl api;

    private X509Certificate assetCertificate;
    private final StandardTermRpcProperties properties = new StandardTermRpcProperties();

    @BeforeEach
    void configureAssetPin() throws Exception {
        assetCertificate = certificate((byte) 1);
        properties.setPeers(Map.of("asset", Set.of(VerifiedServicePeerResolver.fingerprint(assetCertificate))));
        properties.validate();
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST"})
    void rejectsMissingOrUnrecognizedCertificate(String method) throws Exception {
        var filter = filter();
        var chain = mock(FilterChain.class);
        var missing = request(method, null, true);
        missing.addHeader("X-Forwarded-Client-Cert", "asset");
        var missingResponse = new MockHttpServletResponse();
        filter.doFilter(missing, missingResponse, chain);
        assertEquals(401, missingResponse.getStatus());

        var unknownResponse = new MockHttpServletResponse();
        filter.doFilter(request(method, certificate((byte) 2), true), unknownResponse, chain);
        assertEquals(401, unknownResponse.getStatus());

        var cleartextResponse = new MockHttpServletResponse();
        filter.doFilter(request(method, assetCertificate, false), cleartextResponse, chain);
        assertEquals(401, cleartextResponse.getStatus());
        verifyNoInteractions(chain, catalogLinkService);
    }

    @Test
    void rejectsBothControllerMethodsWhenFilterHasNotVerified() {
        ReflectionTestUtils.setField(api, "servletRequest", request("POST", assetCertificate, true));
        assertEquals(UNAUTHORIZED.getCode(),
                assertThrows(ServiceException.class, () -> api.applyCatalogLink(COMMAND)).getCode());
        assertEquals(UNAUTHORIZED.getCode(),
                assertThrows(ServiceException.class, () -> api.queryCatalogLinkOperation(COMMAND.operationId())).getCode());
        verifyNoInteractions(catalogLinkService);
    }

    @Test
    void exactRouteUsesAssetCertificateForWriteAndReceiptReadWithoutUser() throws Exception {
        var registration = new MetadataCatalogLinkRpcConfiguration().metadataCatalogLinkRpcFilter(properties);
        assertEquals(Set.of(MetadataCatalogLinkApi.PATH), Set.copyOf(registration.getUrlPatterns()));
        var operationId = COMMAND.operationId();
        var result = new MetadataCatalogLinkResultDTO(operationId, "sha256", 1L, "APPLIED", null);
        when(catalogLinkService.apply(COMMAND)).thenReturn(result);
        when(catalogLinkService.query(operationId)).thenReturn(result);

        var write = request("POST", assetCertificate, true);
        ReflectionTestUtils.setField(api, "servletRequest", write);
        registration.getFilter().doFilter(write, new MockHttpServletResponse(),
                (req, res) -> assertSame(result, api.applyCatalogLink(COMMAND).getCheckedData()));

        var read = request("GET", assetCertificate, true);
        ReflectionTestUtils.setField(api, "servletRequest", read);
        registration.getFilter().doFilter(read, new MockHttpServletResponse(),
                (req, res) -> assertSame(result, api.queryCatalogLinkOperation(operationId).getCheckedData()));
        verify(catalogLinkService).apply(COMMAND);
        verify(catalogLinkService).query(operationId);
    }

    private StandardTermRpcFilter filter() {
        return new MetadataCatalogLinkRpcConfiguration().metadataCatalogLinkRpcFilter(properties).getFilter();
    }

    private static MockHttpServletRequest request(String method, X509Certificate cert, boolean secure) {
        var request = new MockHttpServletRequest(method, MetadataCatalogLinkApi.PATH);
        request.setSecure(secure);
        if (cert != null) {
            request.setAttribute(VerifiedServicePeerResolver.CERTIFICATE_ATTRIBUTE, new X509Certificate[]{cert});
        }
        return request;
    }

    private static X509Certificate certificate(byte value) throws Exception {
        var certificate = mock(X509Certificate.class);
        when(certificate.getEncoded()).thenReturn(new byte[]{value});
        return certificate;
    }

}
