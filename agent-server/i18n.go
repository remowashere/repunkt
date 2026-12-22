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
		"Speech not understood (speech service unreachable)":       "Spraak niet verstaan (spraakdienst niet bereikbaar)",
		"Heard nothing. Hold 1 while you speak.":                   "Niets verstaan. Houd 1 ingedrukt terwijl je praat.",
		"Could not save it":                                        "Kon het niet opslaan",
		"Daily limit reached":                                      "Daglimiet bereikt",
		"This conversation is full. Start a new question.":         "Dit gesprek is vol. Begin een nieuwe vraag.",
		"Claude is busy. Try again in a moment.":                   "Claude is even druk. Probeer het zo nog eens.",
		"Claude returned an error":                                 "Claude gaf een fout",
		"Claude unreachable":                                       "Claude niet bereikbaar",
		"Conversation not found (older than 30 days or deleted)":   "Gesprek niet gevonden (ouder dan 30 dagen of gewist)",
		"I can't answer that.":                                     "Daar kan ik geen antwoord op geven.",
		"No answer received. Please try again.":                    "Geen antwoord gekregen. Probeer het nog eens.",
		"(Searching took too long; the answer may be incomplete.)": "(Zoeken duurde te lang; het antwoord is mogelijk onvolledig.)",
		"I don't know anything about you yet. Say \"remember that\" and what I should know.": "Ik weet nog niets over je. Zeg \"onthoud voortaan\" en dan wat ik moet weten.",
		"This is what I know about you:": "Dit weet ik over je:",
		"There is nothing to forget.":    "Er is niets om te vergeten.",
		"Forgotten: %s":                  "Vergeten: %s",
		"What should I remember? Say for example: remember that I am vegetarian.": "Wat moet ik onthouden? Zeg bijvoorbeeld: onthoud voortaan dat ik vegetariër ben.",
		"I knew that already: %s": "Wist ik al: %s",
		"The note about you is full. Say \"forget the last one\" or have it cleaned up.": "Het briefje over jou is vol. Zeg \"vergeet het laatste\" of laat het opschonen.",
		"Remembered: %s": "Onthouden: %s",
		"Home control is not set up on this server.": "Huisbediening is op deze server niet ingesteld.",
		"This proposal has expired. Ask again.":      "Dit voorstel is verlopen. Vraag het opnieuw.",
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
