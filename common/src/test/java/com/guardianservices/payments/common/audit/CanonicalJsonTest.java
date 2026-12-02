package com.guardianservices.payments.common.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class CanonicalJsonTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private String canon(String json) throws Exception {
        return CanonicalJson.of(mapper.readTree(json));
    }

    @Test
    void keyOrderAndWhitespaceDoNotMatter() throws Exception {
        assertThat(canon("{\"b\":1,\"a\":{\"y\":[1,2],\"x\":\"v\"}}"))
                .isEqualTo(canon("{ \"a\" : {\"x\":\"v\", \"y\": [1, 2]},\n \"b\": 1 }"))
                .isEqualTo("{\"a\":{\"x\":\"v\",\"y\":[1,2]},\"b\":1}");
    }

    @Test
    void differentContentOrArrayOrderDiffers() throws Exception {
        assertThat(canon("{\"a\":[1,2]}")).isNotEqualTo(canon("{\"a\":[2,1]}"));
        assertThat(canon("{\"a\":1}")).isNotEqualTo(canon("{\"a\":2}"));
        assertThat(canon("{\"a\":\"1\"}")).isNotEqualTo(canon("{\"a\":1}"));
        assertThat(canon("{\"a\":null}")).isNotEqualTo(canon("{}"));
    }

    @Test
    void stringsAreEscapedSoCraftedValuesCannotCollide() throws Exception {
        assertThat(canon("{\"a\":\"x\\\",\\\"b\\\":\\\"y\"}")).isNotEqualTo(canon("{\"a\":\"x\",\"b\":\"y\"}"));
    }

    @Test
    void sha256IsStableAndHexEncoded() {
        assertThat(CanonicalJson.sha256Hex("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }
}
