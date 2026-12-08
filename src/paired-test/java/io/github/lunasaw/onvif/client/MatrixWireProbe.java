package io.github.lunasaw.onvif.client;

import java.io.IOException;
import java.net.URI;
import org.w3c.dom.Element;

/** Test-only bridge to the pinned SDK SOAP transport for fields not exposed by its typed clients. */
public final class MatrixWireProbe {
    private MatrixWireProbe() {}

    public static Element query(OnvifClient client, URI endpoint, String namespace, String action, String body,
            OnvifClient.Credentials credentials) throws IOException, InterruptedException {
        return client.call(endpoint, namespace, action, body, credentials);
    }
}
