package com.agrichain.relay

import org.junit.Assert.assertEquals
import org.junit.Test

/** Body-level validation that is not covered by the contract vectors. */
class V3BodiesTest {

    @Test
    fun `price table round-trips through the parser`() {
        val body = V3Body.PriceTable(
            region = 1,
            version = 2,
            asOf = 100,
            part = 1,
            parts = 2,
            rows = listOf(V3Body.PriceRow(1, 2_500, 4)),
        )

        assertEquals(body, V3Bodies.parse(V3Type.PRICE_TABLE, V3Bodies.encode(body)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `price table parse rejects a part beyond the part count`() {
        val encoded = V3Bodies.encode(
            V3Body.PriceTable(
                region = 1,
                version = 2,
                asOf = 100,
                part = 1,
                parts = 1,
                rows = listOf(V3Body.PriceRow(1, 2_500, 4)),
            ),
        )
        encoded[9] = 2 // part field: region(1) + version(4) + asOf(4)

        V3Bodies.parse(V3Type.PRICE_TABLE, encoded)
    }
}
