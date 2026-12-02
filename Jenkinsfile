// build -> unit -> integration (+ static analysis + SBOM) -> SonarQube -> dependency-check -> package -> deploy (main only)
// Needs on the agent: JDK 21, Docker (Testcontainers), and these Jenkins items:
//   - SonarQube server named "sonarqube" (Manage Jenkins > System) and the SonarScanner for Maven goal below
//   - credential "nvd-api-key" (secret text) so dependency-check can update the NVD data feed
//   - credential "payments-deploy-key" (SSH key) and "payments-deploy-host" (secret text, user@host)
pipeline {
  agent any
  options {
    timestamps()
    timeout(time: 60, unit: 'MINUTES')
    disableConcurrentBuilds()
    buildDiscarder(logRotator(numToKeepStr: '20'))
  }
  tools { jdk 'jdk21' }
  environment {
    MVN = './mvnw -B -ntp'
    // Testcontainers talks to the agent's Docker; the images are pulled per build
    TESTCONTAINERS_RYUK_DISABLED = 'false'
  }

  stages {
    stage('Build') {
      steps { sh '$MVN -DskipTests -Dcheckstyle.skip -Dpmd.skip -Dspotbugs.skip -Djacoco.skip=true compile' }
    }

    stage('Unit tests') {
      steps { sh '$MVN test' }
      post { always { junit allowEmptyResults: true, testResults: '**/target/surefire-reports/*.xml' } }
    }

    // verify = integration tests (Failsafe, Testcontainers) + Checkstyle + PMD + SpotBugs/find-sec-bugs + JaCoCo gates
    // + the CycloneDX aggregate SBOM. The unit tests already ran above, so Surefire is told to select none.
    stage('Integration tests, static analysis, SBOM') {
      steps { sh '$MVN verify -Dtest=NoSuch -Dsurefire.failIfNoSpecifiedTests=false' }
      post {
        always { junit allowEmptyResults: true, testResults: '**/target/failsafe-reports/*.xml' }
        success { archiveArtifacts artifacts: 'target/bom.json,target/bom.xml', allowEmptyArchive: false }
      }
    }

    stage('SonarQube') {
      when { anyOf { branch 'main'; changeRequest() } }
      steps {
        withSonarQubeEnv('sonarqube') {
          sh '$MVN -DskipTests org.sonarsource.scanner.maven:sonar-maven-plugin:sonar -Dsonar.projectKey=payment-platform'
        }
        timeout(time: 10, unit: 'MINUTES') { waitForQualityGate abortPipeline: true }
      }
    }

    // SECURITY A9: fails the build on CVSS >= 7 (the -Psecurity profile sets failBuildOnCVSS=7)
    stage('Dependency check') {
      steps {
        withCredentials([string(credentialsId: 'nvd-api-key', variable: 'NVD_API_KEY')]) {
          sh '$MVN -Psecurity -DskipTests -Dcheckstyle.skip -Dpmd.skip -Dspotbugs.skip -Djacoco.skip=true -DnvdApiKey=$NVD_API_KEY verify'
        }
      }
      post { always { archiveArtifacts allowEmptyArchive: true, artifacts: 'target/dependency-check-report.*' } }
    }

    stage('Package') {
      steps {
        sh '$MVN -DskipTests -Dcheckstyle.skip -Dpmd.skip -Dspotbugs.skip package'
        sh './scripts/systemd/check-units.sh'
        archiveArtifacts artifacts: '*/target/*.jar, scripts/systemd/*, infra/k8s/**', fingerprint: true
      }
    }

    // main only, behind a manual gate: copies the jars to the host and restarts the units one service at a time
    stage('Deploy') {
      when { branch 'main' }
      steps {
        input message: 'Deploy this build to production?', ok: 'Deploy'
        withCredentials([sshUserPrivateKey(credentialsId: 'payments-deploy-key', keyFileVariable: 'KEY'),
                         string(credentialsId: 'payments-deploy-host', variable: 'HOST')]) {
          sh '''
            set -euo pipefail
            # ledger and fraud first, API last, so the API never accepts work its downstream cannot take
            for s in ledger-service fraud-screening orchestrator payment-api reconciliation; do
              scp -i "$KEY" -o StrictHostKeyChecking=yes "$s/target/$s.jar" "$HOST:/opt/payments/$s/$s.jar.new"
              # migrate first, as the owner, in its own one-shot process (SEC-15); a failure stops the deployment here and the
              # old version keeps running. Migrations must therefore stay backward compatible with the running version.
              ssh -i "$KEY" -o StrictHostKeyChecking=yes "$HOST" \
                "mv /opt/payments/$s/$s.jar.new /opt/payments/$s/$s.jar && sudo systemctl start payments-migrate@$s \
                 && sudo systemctl restart payments-$s"
              port=$(case $s in payment-api) echo 20010;; orchestrator) echo 20011;; ledger-service) echo 20012;; fraud-screening) echo 20013;; reconciliation) echo 20014;; esac)
              for i in $(seq 1 60); do
                ssh -i "$KEY" "$HOST" "curl -fsS http://127.0.0.1:$port/actuator/health | grep -q '\\"status\\":\\"UP\\"'" && break
                [ "$i" = 60 ] && { echo "$s did not become healthy"; exit 1; }; sleep 2
              done
              echo "$s deployed"
            done
          '''
        }
      }
    }
  }

  post {
    failure { echo 'Build failed: see the stage that went red. Deployment never runs after a failure.' }
  }
}
