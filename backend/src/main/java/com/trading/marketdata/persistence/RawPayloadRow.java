package com.trading.marketdata.persistence;

/** tb_raw_payload 행. */
public class RawPayloadRow {
    private Long payloadId;
    private String provider;
    private String requestRef;
    private String contentType;
    private String contentHash;
    private byte[] body;

    public Long getPayloadId() { return payloadId; }
    public void setPayloadId(Long v) { payloadId = v; }
    public String getProvider() { return provider; }
    public void setProvider(String v) { provider = v; }
    public String getRequestRef() { return requestRef; }
    public void setRequestRef(String v) { requestRef = v; }
    public String getContentType() { return contentType; }
    public void setContentType(String v) { contentType = v; }
    public String getContentHash() { return contentHash; }
    public void setContentHash(String v) { contentHash = v; }
    public byte[] getBody() { return body; }
    public void setBody(byte[] v) { body = v; }
    public int getByteSize() { return body == null ? 0 : body.length; }
}
