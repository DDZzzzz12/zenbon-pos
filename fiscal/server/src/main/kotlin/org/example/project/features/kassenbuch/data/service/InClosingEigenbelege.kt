package org.example.project.features.kassenbuch.data.service

import org.example.project.features.kassenbuch.domain.models.EigenbelegContent

/**
 * Where an in-closing writer (the top-up and Geldtransit legs, the tip payouts, the count's difference) takes the
 * document of the Eigenbeleg it books. The closing rendered every one of them before its transaction (lead ruling 6,
 * (A″)), so a writer never renders: it asks for the document of [content] at the point it links it, and the row is
 * recorded there, in the closing's transaction, in booking order.
 */
interface InClosingEigenbelege {
    /** Records the document of the Eigenbeleg [content] says and returns its id. Non-suspend; the caller's transaction. */
    fun documentFor(content: EigenbelegContent): Long
}
