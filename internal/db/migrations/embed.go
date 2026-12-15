package migrations

import (
	"embed"
	"errors"
	"io/fs"

	"github.com/pressly/goose/v3"
)

//go:embed all:*
var files embed.FS

// FS returns the versioned Goose migration files embedded in the server.
func FS() fs.FS {
	return files
}

// RequiredVersions lists the Goose migrations required by this binary.
func RequiredVersions() ([]int64, error) {
	paths, err := fs.Glob(FS(), "*.sql")
	if err != nil {
		return nil, err
	}
	if len(paths) == 0 {
		return nil, errors.New("no embedded application migrations")
	}
	versions := make([]int64, 0, len(paths))
	for _, path := range paths {
		version, err := goose.NumericComponent(path)
		if err != nil {
			return nil, err
		}
		versions = append(versions, version)
	}
	return versions, nil
}
