package main

import (
	"bufio"
	"context"
	"fmt"
	"os"
	"strings"
	"time"

	"maunium.net/go/mautrix/crypto/verificationhelper"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"
)

// verify lets another device of your account (e.g. Element X) verify the gateway session once, with emoji (SAS).
// Run it while 'serve' is NOT running (same crypto store).
//
//	mp02-gateway verify         sends a request; accept it in your other client
//	mp02-gateway verify wait    waits for a request that you start from your other client
//
// With MP02GW_VERIFY_AUTO=1 the emoji are confirmed without asking (local tests only).
func verify(c config) error {
	g, err := newGateway(c)
	if err != nil {
		return err
	}
	defer g.crypto.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Minute)
	defer cancel()

	cb := &verifyCallbacks{done: make(chan error, 1), auto: os.Getenv("MP02GW_VERIFY_AUTO") == "1", own: g.cli.UserID}
	vh := verificationhelper.NewVerificationHelper(g.cli, g.crypto.Machine(), verificationhelper.NewInMemoryVerificationStore(), cb, false, false, true)
	cb.vh = vh
	if err := vh.Init(ctx); err != nil {
		return err
	}
	go func() {
		for ctx.Err() == nil {
			_ = g.cli.SyncWithContext(ctx)
		}
	}()
	if len(os.Args) > 2 && (os.Args[2] == "wait" || os.Args[2] == "wacht") {
		fmt.Println("Waiting for a verification request. Start it in your other client (e.g. Element X: Settings → Sessions → MP02-gateway → Verify).")
	} else {
		time.Sleep(2 * time.Second) // sync first, so our own devices are known
		txn, err := vh.StartVerification(ctx, g.cli.UserID)
		if err != nil {
			return err
		}
		cb.txn = txn
		fmt.Println("Verification request sent to your own devices. Accept it in your other client (e.g. Element X).")
	}
	select {
	case err := <-cb.done:
		if err == nil {
			fmt.Println("Done: the gateway session is verified.")
			time.Sleep(2 * time.Second) // let the last events go out
		}
		return err
	case <-ctx.Done():
		return fmt.Errorf("no verification within 10 minutes")
	}
}

type verifyCallbacks struct {
	vh   *verificationhelper.VerificationHelper
	txn  id.VerificationTransactionID
	own  id.UserID
	auto bool
	done chan error
}

func (v *verifyCallbacks) VerificationRequested(ctx context.Context, txn id.VerificationTransactionID, from id.UserID, fromDevice id.DeviceID) {
	if from != v.own {
		fmt.Println("Ignored request from another user:", from)
		return
	}
	fmt.Println("Request from own device", fromDevice, "- accepting")
	v.txn = txn
	go func() {
		if err := v.vh.AcceptVerification(context.Background(), txn); err != nil {
			v.done <- err
		}
	}()
}

func (v *verifyCallbacks) VerificationReady(ctx context.Context, txn id.VerificationTransactionID, otherDevice id.DeviceID, sas, _ bool, _ *verificationhelper.QRCode) {
	if !sas {
		v.done <- fmt.Errorf("the other device does not support emoji verification")
		return
	}
	if txn == v.txn { // we started it, so we also start the emoji step
		// not directly: this callback runs while the helper holds its lock and has not saved the state yet
		go func() {
			time.Sleep(500 * time.Millisecond)
			if err := v.vh.StartSAS(context.Background(), txn); err != nil {
				fmt.Println("starting emoji step:", err, "(waiting for the other device)")
			}
		}()
	}
}

func (v *verifyCallbacks) ShowSAS(ctx context.Context, txn id.VerificationTransactionID, emojis []rune, desc []string, _ []int) {
	fmt.Println("\nCompare with your other device:")
	for i, e := range emojis {
		fmt.Printf("  %c  %s\n", e, desc[i])
	}
	ok := v.auto
	if !ok {
		fmt.Print("\nDo they match? Type 'yes' and Enter: ")
		line, _ := bufio.NewReader(os.Stdin).ReadString('\n')
		a := strings.TrimSpace(strings.ToLower(line))
		ok = a == "yes" || a == "y" || a == "ja"
	}
	if !ok {
		_ = v.vh.CancelVerification(ctx, txn, event.VerificationCancelCodeSASMismatch, "emoji do not match")
		v.done <- fmt.Errorf("cancelled: emoji did not match")
		return
	}
	go func() {
		if err := v.vh.ConfirmSAS(context.Background(), txn); err != nil {
			v.done <- err
		}
	}()
}

func (v *verifyCallbacks) VerificationCancelled(ctx context.Context, txn id.VerificationTransactionID, code event.VerificationCancelCode, reason string) {
	v.done <- fmt.Errorf("cancelled by the other device: %s (%s)", reason, code)
}

func (v *verifyCallbacks) VerificationDone(ctx context.Context, txn id.VerificationTransactionID, _ event.VerificationMethod) {
	v.done <- nil
}
