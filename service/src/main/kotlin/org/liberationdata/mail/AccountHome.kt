package org.liberationdata.mail

/**
 * The account's own home folder, which other programs of the person's take whatever HOME says (GNOME's Evolution Data
 * Server, a person's own OAuth clients): the app names it where it gives this service another home (#642,
 * electron/service.cjs's mail.account.home), else user.home.
 */
internal fun accountHome(property: (String) -> String? = System::getProperty): String = property("mail.account.home") ?: property("user.home")!!
