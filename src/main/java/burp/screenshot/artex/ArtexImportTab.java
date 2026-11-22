package burp.screenshot.artex;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.core.ByteArray;
import burp.api.montoya.http.HttpService;
import burp.api.montoya.http.message.HttpHeader;
import burp.api.montoya.http.message.HttpRequestResponse;
import burp.api.montoya.http.message.requests.HttpRequest;
import burp.api.montoya.http.message.responses.HttpResponse;
import com.google.gson.Gson;

import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * "Artex" suite tab: import an Artex Burp bundle into the Site Map.
 *
 * <p>The bundle is a zip with manifest.json plus raw request/response files.
 * Items are added to the Site Map with their response attached, so the
 * ScreenshotPoC tab (which now includes ToolType.TARGET) can render both
 * sides exactly as captured.
 */
public final class ArtexImportTab extends JPanel {

    private static final String BUNDLE_FORMAT = "artex.burp.bundle/1";
    private static final int MAX_EXCHANGES = 500;
    private static final long MAX_ENTRY_BYTES = 32L * 1024 * 1024;
    private static final long MAX_TOTAL_BYTES = 200L * 1024 * 1024;

    private final MontoyaApi api;
    private final JTextArea log = new JTextArea(18, 100);
    private final JLabel status = new JLabel("Select a .zip exported from AI_agent. Bundles contain raw credentials — handle them as sensitive.");

    public ArtexImportTab(MontoyaApi api) {
        super(new BorderLayout(8, 8));
        this.api = api;
        setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));

        JButton choose = new JButton("Import bundle...");
        choose.addActionListener(event -> chooseBundle());
        JButton clear = new JButton("Clear log");
        clear.addActionListener(event -> log.setText(""));

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        actions.add(choose);
        actions.add(clear);

        JPanel top = new JPanel();
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        top.add(status);
        top.add(actions);

        log.setEditable(false);
        log.setLineWrap(false);
        log.setFont(api.userInterface().currentEditorFont());

        add(top, BorderLayout.NORTH);
        add(new JScrollPane(log), BorderLayout.CENTER);
        api.userInterface().applyThemeToComponent(this);
    }

    private void chooseBundle() {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Open Artex Burp bundle");
        chooser.setFileFilter(new FileNameExtensionFilter("Artex bundle (*.zip)", "zip"));
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File file = chooser.getSelectedFile();
        SwingUtilities.invokeLater(() -> importBundle(file));
    }

    private void importBundle(File file) {
        status.setText("Importing " + file.getName() + "...");
        log.append("Bundle: " + file.getAbsolutePath() + "\n");
        int imported = 0;
        int skipped = 0;
        try (ZipFile zip = new ZipFile(file)) {
            ZipEntry manifestEntry = zip.getEntry("manifest.json");
            if (manifestEntry == null) throw new IOException("manifest.json is missing");
            if (manifestEntry.getSize() > 8L * 1024 * 1024) throw new IOException("manifest.json is too large");
            Bundle bundle;
            try (InputStreamReader reader = new InputStreamReader(zip.getInputStream(manifestEntry), StandardCharsets.UTF_8)) {
                bundle = new Gson().fromJson(reader, Bundle.class);
            }
            if (bundle == null || bundle.findings == null) throw new IOException("manifest has no findings");
            if (!BUNDLE_FORMAT.equals(bundle.format)) {
                throw new IOException("unsupported bundle format: " + bundle.format);
            }
            log.append("Format: " + bundle.format + " scope=" + bundle.scope
                    + " findings=" + bundle.findings.size() + "\n");

            int seen = 0;
            long totalBytes = 0;
            for (Finding finding : bundle.findings) {
                if (finding == null || finding.exchanges == null) continue;
                for (Exchange exchange : finding.exchanges) {
                    if (++seen > MAX_EXCHANGES) throw new IOException("bundle exceeds " + MAX_EXCHANGES + " exchanges");
                    try {
                        long size = entrySize(zip, exchange.request) + entrySize(zip, exchange.response);
                        if (size > MAX_ENTRY_BYTES * 2) throw new IOException("exchange is too large");
                        totalBytes += size;
                        if (totalBytes > MAX_TOTAL_BYTES) throw new IOException("bundle exceeds 200 MiB");
                        importExchange(zip, finding, exchange);
                        imported++;
                        log.append("OK  " + finding.title + " · " + exchange.role
                                + " · " + exchange.host + ":" + exchange.port + "\n");
                    } catch (Exception error) {
                        skipped++;
                        log.append("FAIL " + exchange.host + " · " + error.getMessage() + "\n");
                    }
                }
            }
            status.setText("Imported " + imported + " item(s), skipped " + skipped + ".");
            log.append("\nImported " + imported + ", skipped " + skipped + ". Open Target > Site map.\n");
            api.logging().logToOutput("AI_agent import: " + imported + " item(s), skipped " + skipped);
        } catch (Exception error) {
            status.setText("Import failed: " + error.getMessage());
            log.append("FAILED: " + error + "\n");
            api.logging().logToError("AI_agent import failed: " + error);
        }
    }

    private void importExchange(ZipFile zip, Finding finding, Exchange exchange) throws IOException {
        if (exchange == null || exchange.host == null || exchange.request == null || exchange.response == null) {
            throw new IOException("exchange is incomplete");
        }
        byte[] requestBytes = readEntry(zip, exchange.request);
        byte[] responseBytes = readEntry(zip, exchange.response);
        HttpService service = HttpService.httpService(exchange.host, exchange.port, exchange.secure);

        HttpRequest request;
        if ("2".equals(exchange.http_version)) {
            request = http2Request(service, requestBytes);
        } else {
            request = HttpRequest.httpRequest(service, ByteArray.byteArray(requestBytes));
        }
        HttpResponse response = HttpResponse.httpResponse(ByteArray.byteArray(responseBytes));
        if ("2".equals(exchange.http_version)) {
            response = response.withHttpVersion("HTTP/2");
        }
        String note = buildNote(finding, exchange);
        HttpRequestResponse item = HttpRequestResponse.httpRequestResponse(request, response);
        item.annotations().setNotes(note);
        api.siteMap().add(item);
    }

    private HttpRequest http2Request(HttpService service, byte[] requestBytes) throws IOException {
        int split = indexOf(requestBytes, "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        byte[] head = split >= 0 ? java.util.Arrays.copyOfRange(requestBytes, 0, split) : requestBytes;
        byte[] body = split >= 0 ? java.util.Arrays.copyOfRange(requestBytes, split + 4, requestBytes.length) : new byte[0];
        String[] lines = new String(head, StandardCharsets.ISO_8859_1).split("\r\n");
        if (lines.length == 0) throw new IOException("empty HTTP/2 request");
        String[] first = lines[0].split(" ");
        String method = first.length > 0 ? first[0] : "GET";
        String path = first.length > 1 ? first[1] : "/";
        String authority = service.host();
        List<HttpHeader> headers = new ArrayList<>();
        headers.add(HttpHeader.httpHeader(":method", method));
        headers.add(HttpHeader.httpHeader(":path", path));
        headers.add(HttpHeader.httpHeader(":scheme", service.secure() ? "https" : "http"));
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon <= 0) continue;
            String name = lines[i].substring(0, colon).trim();
            String value = lines[i].substring(colon + 1).trim();
            if (name.equalsIgnoreCase("Host")) {
                authority = value;
                continue;
            }
            headers.add(HttpHeader.httpHeader(name, value));
        }
        headers.add(3, HttpHeader.httpHeader(":authority", authority));
        return HttpRequest.http2Request(service, headers, ByteArray.byteArray(body));
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static long entrySize(ZipFile zip, String name) throws IOException {
        if (name == null) return 0;
        ZipEntry entry = zip.getEntry(name);
        return entry == null ? 0 : Math.max(0, entry.getSize());
    }

    private static byte[] readEntry(ZipFile zip, String name) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) throw new IOException("missing entry " + name);
        if (entry.getSize() > MAX_ENTRY_BYTES) throw new IOException("entry is too large: " + name);
        try (var in = zip.getInputStream(entry)) {
            byte[] data = in.readNBytes((int) MAX_ENTRY_BYTES + 1);
            if (data.length > MAX_ENTRY_BYTES) throw new IOException("entry is too large: " + name);
            return data;
        }
    }

    private static String buildNote(Finding finding, Exchange exchange) {
        StringBuilder note = new StringBuilder();
        if (finding.id != null) note.append("Finding ").append(finding.id).append(": ");
        note.append(finding.title == null ? "untitled" : finding.title);
        if (exchange.role != null && !exchange.role.isBlank()) note.append(" · ").append(exchange.role);
        if (exchange.note != null && !exchange.note.isBlank()) note.append(" · ").append(exchange.note);
        if (exchange.captured_at_iso != null && !exchange.captured_at_iso.isBlank()) {
            note.append(" · captured ").append(exchange.captured_at_iso);
        }
        return note.toString();
    }

    // Gson models: field names mirror manifest.json.
    private static final class Bundle {
        String format;
        String scope;
        TaskRef task;
        List<Finding> findings;
    }

    private static final class TaskRef {
        String id;
        String name;
    }

    private static final class Finding {
        String id;
        String title;
        String severity;
        String vuln_class;
        List<Exchange> exchanges;
    }

    private static final class Exchange {
        String id;
        String role;
        String note;
        String host;
        int port;
        boolean secure;
        String http_version;
        String request;
        String response;
        long captured_at;
        String captured_at_iso;
    }
}
