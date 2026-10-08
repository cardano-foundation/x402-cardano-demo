package dotenv

import (
	"os"
	"path/filepath"
	"testing"
)

func TestLoad(t *testing.T) {
	path := filepath.Join(t.TempDir(), ".env")
	content := "# comment\nDOTENV_A=plain\nDOTENV_B=addr_test1x   # inline comment\nDOTENV_C=\"quoted # kept\"\nexport DOTENV_D=exported\nDOTENV_SET=from-file\n"
	if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
	t.Setenv("DOTENV_SET", "from-env")
	for _, key := range []string{"DOTENV_A", "DOTENV_B", "DOTENV_C", "DOTENV_D"} {
		t.Setenv(key, "")
		os.Unsetenv(key)
	}
	if err := Load(path); err != nil {
		t.Fatal(err)
	}
	for key, want := range map[string]string{"DOTENV_A": "plain", "DOTENV_B": "addr_test1x", "DOTENV_C": "quoted # kept", "DOTENV_D": "exported", "DOTENV_SET": "from-env"} {
		if got := os.Getenv(key); got != want {
			t.Errorf("%s = %q, want %q", key, got, want)
		}
	}
	if err := Load(filepath.Join(t.TempDir(), "missing")); err != nil {
		t.Errorf("a missing file is not an error: %v", err)
	}
}
