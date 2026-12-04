# Hashicorp Vault Pipeline Plugin

Enables the use of vault from within a pipeline.

### Development

All build and test commands run inside Docker — no local Maven/JDK required.

```bash
make build    # build the test image (Jenkins 2.555.1 + JDK 21)
make test     # run the JUnit 5 test suite inside the image
make plugin   # produce target/hashicorp-vault-pipeline.hpi
make clean    # remove target/
```

The image caches Maven dependencies in its layer; the test run mounts
`~/.m2` so subsequent runs skip downloads. Override the image tag or
Maven cache location via env:

```bash
make build IMAGE=my-vault-test:dev
make test  M2=/tmp/m2
```

#### Integration smoke test (Jenkins + real Vault)

After `make plugin`, bring up Jenkins + HashiCorp Vault:

```bash
docker compose up --build
```

- Vault dev server: http://localhost:8200 (root token: `root`)
- Jenkins: http://localhost:8080 (`admin` / `admin`)
- Job `vault-smoke-test` is auto-created; it exercises `vault()` in
  `environment{}`, inline `script{}`, and `withEnv` macro expansion
  against a live Vault seeded with KV v1 and KV v2 secrets.

### Dependencies

- [hashicorp-vault-plugin](https://github.com/jenkinsci/hashicorp-vault-plugin)
- [credentials-plugin](https://github.com/jenkinsci/credentials-plugin)

### Examples

##### Using global vault configuration

```
pipeline {
    agent any
    environment {
        SECRET = vault path: 'secrets', key: 'username'
    }
    stages {
        stage("read vault key") {
            steps {
                echo "${SECRET}"
            }
        }
    }
}
```

##### Using pipeline specific configuration

```
pipeline {
    agent any
    environment {
        SECRET = vault path: 'secrets', key: 'username', vaultUrl: 'https://my-vault.com:8200', credentialsId: 'my-creds', engineVersion: "2"
    }
    stages {
        stage("read vault key") {
            steps {
                echo "${SECRET}"
            }
        }
    }
}
```

##### Writing to a path: `vaultWrite`

`vaultWrite` sends a write (POST) to a Vault path and returns the response
data. Use it for secrets engines that issue a credential on write, for example
a GitHub App token limited to some repositories with the
[GitHub secrets engine](https://github.com/martinbaillie/vault-plugin-secrets-github):

```
def token = vaultWrite path: 'github/token', key: 'token',
                       data: [org_name    : 'my-org',
                              repositories: ['repo-a', 'repo-b'],
                              permissions : [contents: 'read']]
```

| Parameter | Required | Meaning |
|---|---|---|
| `path` | yes | Vault path, without `/v1/` |
| `data` | no | Map of the fields to send. Values may be strings, numbers, booleans, lists and maps; they are sent as JSON |
| `key` | no | Return only this field of the response data. Without it, the whole response data is returned as a map |
| `credentialsId`, `vaultUrl` | no | As for `vault`; the global configuration is used when omitted |
| `engineVersion` | no | `1` (default): the path is used exactly as given. `2`: write a KV v2 secret (`data/` is inserted into the path and the fields are wrapped in `data`) |

The default engine version differs from `vault` on purpose: with engine version
2, a secrets engine endpoint such as `github/token` would become
`github/data/token`.

Only the path, the credentials ID and the Vault URL are logged, never the data
or the response. The returned value is not masked: do not print it, and pass it
on only in masked form (for example `httpRequest` with
`customHeaders: [[name: '...', value: token, maskValue: true]]`) or through
the Mask Passwords plugin (below).

##### Masking secrets in console output
By default, the plugin does not hide any accidental printing of secret to console. This becomes an issue because `set -x` is set by default in pipeline, so each command with the secrets being passed in will be printed.

[Masked Password Plugin is Required](https://wiki.jenkins.io/display/JENKINS/Mask+Passwords+Plugin)

```
pipeline {
    agent any
    environment {
        SECRET1    = vault path: 'secrets', key: 'password1', vaultUrl: 'https://my-vault.com:8200', credentialsId: 'my-creds', engineVersion: "2"
        SECRET2    = vault path: 'secrets', key: 'password2', vaultUrl: 'https://my-vault.com:8200', credentialsId: 'my-creds', engineVersion: "2"
        NOT_SECRET = vault path: 'secrets', key: 'username', vaultUrl: 'https://my-vault.com:8200', credentialsId: 'my-creds', engineVersion: "2"
    }
    stages {
        stage("read vault key") {
            steps {
              wrap([$class: 'MaskPasswordsBuildWrapper', varPasswordPairs: [[password: env['SECRET1'], var: 'SECRET'], [password: env['SECRET2'], var: 'SECRET']]]) {
                echo "These secrets will be masked: ${SECRET1} and ${SECRET2}"
                echo "This secret will be printed in clear text: ${NOT_SECRET}"
              }
            }
        }
    }
}
```
