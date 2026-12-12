package org.graphiks.kadre

/**
 * Garantit une compilation non vide sur chaque cible de l'umbrella : sans source commune,
 * Kotlin/Native ne produit aucun klib et la publication de la cible échoue.
 */
internal object KadreUmbrella
