// Package dotenv loads the demo's .env files, which the TypeScript services
// read with dotenv. Variables already set in the environment win.
package dotenv

import (
	"bufio"
	"os"
	"strings"
)

// Load sets KEY=VALUE lines from path that are not already in the
// environment. A missing file is not an error; values are never logged.
func Load(path string) error {
	f, err := os.Open(path)
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		return err
	}
	defer f.Close()
	scanner := bufio.NewScanner(f)
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		key, value, ok := strings.Cut(strings.TrimPrefix(line, "export "), "=")
		if !ok {
			continue
		}
		key, value = strings.TrimSpace(key), strings.TrimSpace(value)
		if len(value) >= 2 && (value[0] == '"' || value[0] == '\'') && value[len(value)-1] == value[0] {
			value = value[1 : len(value)-1]
		} else if i := strings.Index(value, " #"); i >= 0 {
			// Like npm dotenv, an unquoted value ends at an inline comment.
			value = strings.TrimSpace(value[:i])
		}
		if _, set := os.LookupEnv(key); !set && key != "" {
			_ = os.Setenv(key, value)
		}
	}
	return scanner.Err()
}
