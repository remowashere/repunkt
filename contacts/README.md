# Contacts

The phone's address book for the Punkt MP02, in the keypad-menu style of repunkt's other apps.
It reads and writes Android's own contacts store (`ContactsContract`), so whatever syncs into it — iCloud via
DAVx5, a SIM, anything else — shows up here, and changes go back the same way.
Plain Android API plus repunkt's own `ui/` layer; no Gradle. MIT.

## Keys

List

| Key | |
|---|---|
| ▲▼ | move |
| Punkt | open the contact (first row: **New contact**) |
| 0–9 | keypad search: 2 = abc … 9 = wxyz, matched at the start of words; typing on runs into the next word; 0 separates parts (`2660867` = "Anna … Vos"). From 3 digits on, phone numbers containing them match too (`0612…` also finds `+31 6 12…`). |
| * | clear the search |
| Back | delete the last search digit; with no search, leave |
| # | new contact |
| Call | call the contact's default number |

Contact

| Key | |
|---|---|
| Punkt on a number | call it |
| # on a number | text it (opens the SMS app) |
| Punkt on an email | write an email (if an email app is installed) |
| Call | call the focused number, else the default one |
| Favourite / Edit / Delete | rows at the bottom; **Delete** asks once more: press **#** to confirm |

Edit form: Punkt edits a field (a text field with the T9 keyboard; Punkt = done, Back on an empty field = cancel),
**#** on a number or email changes its type (Mobile → Home → Work → Main → Other), **Save** writes it.
Emptying a number or email and saving removes it. Back with unsaved changes asks for a second Back.

## Where contacts go

- New contacts are written to the account that already holds the most contacts, leaving out SIM and
  "on this phone" accounts — with DAVx5 that is the synced iCloud address book. The Save row shows which.
  If there is none, the contact is saved on the phone only (and the app says so).
- Edits change the existing data rows; Delete deletes the contact's raw contacts. Both go through the normal
  provider API, so DAVx5 sends them to iCloud on its next sync.
- Favourites are Android's own "starred" flag; they are listed first.

## For other apps

| Intent | Does |
|---|---|
| `VIEW` a contact URI | opens that contact; Back returns to the caller |
| `INSERT` (with `phone`, `name`, `email` extras) | new-contact form, prefilled; returns the new contact |
| `INSERT_OR_EDIT` | list: **New contact with …** or pick a contact to add the number to |
| `PICK` / `GET_CONTENT` for contacts or phone numbers | returns a contact lookup URI, or a `Phone` data URI |
| `com.android.contacts.action.SHOW_OR_CREATE_CONTACT` (`tel:` / `mailto:`) | shows the matching contact, or offers to create one |

## Build

```
BUILD_TOOLS=36.0.0 JAVA_HOME=/opt/homebrew/opt/openjdk@17 bash contacts/build.sh
adb install -r contacts/build/contacts.apk
adb shell pm grant com.repunkt.contacts android.permission.READ_CONTACTS
adb shell pm grant com.repunkt.contacts android.permission.WRITE_CONTACTS
adb shell pm grant com.repunkt.contacts android.permission.CALL_PHONE
```

The app also asks for these permissions itself on first start.
