package main

import (
	"crypto/pbkdf2"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"errors"
	"os"
	"path/filepath"
)

// Header-safe even for non-ASCII passwords. Store only a salted verifier.
func phoneCredential(password string) string {
	sum := sha256.Sum256([]byte(password))
	return base64.StdEncoding.EncodeToString(sum[:])
}

type verifier []byte

const saltLen = 16

func derive(credential string, salt []byte) []byte {
	key, err := pbkdf2.Key(sha256.New, credential, salt, 200000, 32)
	if err != nil {
		panic(err)
	} // fixed, valid output length
	return key
}
func (v verifier) accepts(credential string) bool {
	return len(v) == saltLen+32 && len(credential) == 44 &&
		subtle.ConstantTimeCompare(v[saltLen:], derive(credential, v[:saltLen])) == 1
}
func passwordFile() (string, error) {
	dir, err := os.UserConfigDir()
	if err != nil {
		return "", err
	}
	return filepath.Join(dir, "DPassHub", "password.v1"), nil
}
func configurePassword(path, password string) (verifier, error) {
	if password == "" {
		data, err := os.ReadFile(path)
		if os.IsNotExist(err) {
			return nil, nil
		}
		if err == nil && len(data) != saltLen+32 {
			return nil, errors.New("invalid password file; set a new password")
		}
		return data, err
	}
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0700); err != nil {
		return nil, err
	}
	salt := make([]byte, saltLen)
	rand.Read(salt)
	data := append(salt, derive(phoneCredential(password), salt)...)
	tmp, err := os.CreateTemp(dir, ".password-*")
	if err != nil {
		return nil, err
	}
	defer os.Remove(tmp.Name())
	_, err = tmp.Write(data)
	if closeErr := tmp.Close(); err == nil {
		err = closeErr
	}
	if err == nil {
		err = os.Rename(tmp.Name(), path)
	}
	return data, err
}
