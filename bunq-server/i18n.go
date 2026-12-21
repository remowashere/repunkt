package main

// Messages are written in English; the phone says which language it wants (Accept-Language), and
// a translation is used when there is one. Add a language by adding a table below.

import (
	"fmt"
	"net/http"
	"strings"
)

var translations = map[string]map[string]string{
	"nl": {
		"Account number not valid (check digits wrong or too short). Choose a payee or say it again.": "Rekeningnummer niet geldig (controlecijfers kloppen niet of te kort). Kies een begunstigde of spreek het opnieuw in.",
		"Bank code heard as %s, corrected to %s. Check the account number.":                           "Bankcode verstaan als %s, verbeterd naar %s. Controleer het rekeningnummer.",
		"Account number not understood (%s). Choose the payee or say it again.":                       "Rekeningnummer niet goed verstaan (%s). Kies de ontvanger of spreek het opnieuw in.",
		"Account number not fully understood. Did you mean one of these?":                             "Rekeningnummer niet helemaal verstaan. Bedoel je een van deze?",
		"Not sure who \"%s\" is. Choose, or put the IBAN in the contact on your phone.":               "Niet zeker wie \"%s\" is. Kies, of zet het IBAN in het contact op je telefoon.",
		"Nobody found named \"%s\". Choose a payee or say the account number.":                        "Niemand gevonden met de naam \"%s\". Kies een begunstigde of spreek het rekeningnummer in.",
		"Unknown payee": "Onbekende ontvanger",
		"Payments are switched off on the server":                           "Betalen staat uit op de server",
		"Too many wrong PINs. Try again in an hour.":                        "Te vaak een verkeerde pincode. Probeer het over een uur opnieuw.",
		"Three wrong PINs: payments are blocked for an hour.":               "Drie keer een verkeerde pincode: betalen is een uur geblokkeerd.",
		"Wrong PIN (%d attempt left)":                                       "Verkeerde pincode (nog %d poging)",
		"Wrong PIN (%d attempts left)":                                      "Verkeerde pincode (nog %d pogingen)",
		"Account number is not valid":                                       "Rekeningnummer klopt niet",
		"Amount is not valid":                                               "Bedrag klopt niet",
		"Description too long (max. 140 characters)":                        "Omschrijving te lang (max. 140 tekens)",
		"Bank not reachable":                                                "Bank niet bereikbaar",
		"Payments are not possible from this account":                       "Van deze rekening kan niet betaald worden",
		"From and to are the same account":                                  "Van en naar zijn dezelfde rekening",
		"Payee name is missing":                                             "Naam van de ontvanger ontbreekt",
		"Bank not reachable; check in the bunq app whether it went through": "Bank niet bereikbaar; controleer in de bunq-app of het gelukt is",
		"too many failed attempts":                                          "te veel mislukte pogingen",
		"no access":                                                         "geen toegang",
		"bunq not reachable":                                                "bunq niet bereikbaar",
		"bad account":                                                       "ongeldige rekening",
		"unknown account":                                                   "onbekende rekening",
		"bad request":                                                       "ongeldig verzoek",
		"no audio":                                                          "geen geluid",
		"transcription failed":                                              "spraak omzetten mislukt",
		"bunq refused: %s":                                                  "bunq weigerde: %s",
		"new payee":                                                         "nieuwe ontvanger",
		"over the daily limit (€ %s paid today)":                            "boven de daglimiet (vandaag al € %s betaald)",
		"Paid":                            "Betaald",
		"Transferred to your own account": "Overgeboekt naar eigen rekening",
		"Prepared (%s). Approve it in the bunq app.": "Klaargezet (%s). Keur hem goed in de bunq-app.",
		"could not save": "kon het niet opslaan",
	},
}

// language: the first language of the request's Accept-Language that we have, else "en".
func language(r *http.Request) string {
	for _, part := range strings.Split(r.Header.Get("Accept-Language"), ",") {
		tag := strings.ToLower(strings.TrimSpace(strings.SplitN(part, ";", 2)[0]))
		base := strings.SplitN(strings.SplitN(tag, "-", 2)[0], "_", 2)[0]
		if base == "en" {
			return "en"
		}
		if _, ok := translations[base]; ok {
			return base
		}
	}
	return "en"
}

// tr translates an English message (a fmt format when args are given).
func tr(lang, msg string, args ...any) string {
	if t, ok := translations[lang][msg]; ok {
		msg = t
	}
	if len(args) > 0 {
		return fmt.Sprintf(msg, args...)
	}
	return msg
}
