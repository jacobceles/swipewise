# Pretend bank pages

Two pages that behave like the banks' offer pages, as far as the app's scripts look at them: sign-in, the card picker, the
list, adding, the wallet. Every store in them is made up.

A debug build with these files on the phone shows them at the bank's address and sends nothing to the network
(`fakePage` in `OfferBankPlugin.kt`; a release build has no such code path).

```bash
tool/offers_fake/install.sh emulator-5554            # everything works
tool/offers_fake/install.sh emulator-5554 some-fail  # one offer never sticks
tool/offers_fake/install.sh emulator-5554 off        # the real banks again
```

Scenarios: `normal`, `some-fail`, `all-fail`, `no-offers`, `no-cards`, `unreadable`, `changed` (a list that is
read, but wrongly), `trouble`, `signed-out` (midway), `code` (asked for after the password). `no-cards`, `trouble`, `signed-out` and `code` change Chase only. Any text
signs you in; at U.S. Bank, a username with "business" in it is a second login with deals of its own, and one
with "again" has all of them added already. What was added stays
until the login is disconnected in the app.

They prove the app's side, not the bank's: a bank that changes its page only shows in a real sign-in.
