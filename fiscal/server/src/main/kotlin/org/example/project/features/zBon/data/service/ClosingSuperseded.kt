package org.example.project.features.zBon.data.service

/**
 * Thrown inside the closing's locked transaction, before its first insert, when the forecast re-derived there differs
 * from the one rendered before it: it rolls the transaction back (only the table release's UPDATEs ran), and the
 * closing starts again from its pre-check. Not an `SQLException`, so no database retry ever takes it.
 */
internal class ClosingSuperseded : Exception("The Ladenkasse changed while the closing's Eigenbelege were rendered")
