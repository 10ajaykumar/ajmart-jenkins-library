/*
 * AJMart pipeline. Every part runs in a short-lived pod in EKS, in its own namespace:
 *
 *   jenkins-ci       every branch: changed services -> tests -> SonarQube -> quality gate
 *                    main only:    -> build the images ONCE -> Trivy -> push to ECR
 *   jenkins-staging  main: new tags for staging, then wait until staging runs them
 *                    main: approval (no pod waits for it)
 *   jenkins-prod     main: production gets exactly the tags that staging has
 *
 * Jenkins only changes the GitOps repo. Argo CD sees the new tags and deploys them.
 *
 * Needs in Jenkins:
 *   cloud         Kubernetes cloud "eks" (the namespaces come from the GitOps repo, platform/jenkins)
 *   credentials   github-creds (user name + token that can write to the GitOps repo only)
 *   tools         Git "Default", SonarQube Scanner "sonar-scanner"
 *   system        SonarQube server "sonar-server", environment variable NOTIFY_EMAIL (optional)
 *   SonarQube     webhook to http://JENKINS_PRIVATE_IP:8080/sonarqube-webhook/
 */
def call(Map config = [:]) {
    def gitopsRepo   = config.gitopsRepo ?: error('microservicePipeline: gitopsRepo is required')
    def approvers    = config.approvers ?: error('microservicePipeline: approvers is required')
    def stagingUrl   = config.stagingUrl ?: ''
    def deployBranch = config.deployBranch ?: 'main'
    def environments = config.environmentsDir ?: 'application/environments'
    def region       = config.region ?: 'us-east-1'
    def cloudName    = config.cloud ?: 'eks'
    def waitSeconds  = config.waitSeconds ?: 900

    def buildPod  = libraryResource('pods/build.yaml')
    def deployPod = libraryResource('pods/deploy.yaml')

    def changed = []        // services to build: [[name, path, ecrRepo], ...]
    def failedStage = 'Start'

    def begin = { String stageName ->
        failedStage = stageName
        currentBuild.description = "${stageName}${changed ? ' | ' + changed*.name.join(', ') : ''}"
    }
    def mail = { String subject, String body ->
        if (env.NOTIFY_EMAIL) {
            emailext(to: env.NOTIFY_EMAIL, subject: subject, body: body)
        } else {
            echo 'NOTIFY_EMAIL is not set in Jenkins, so no email was sent.'
        }
    }
    def deploys = { env.BRANCH_NAME == deployBranch && !changed.isEmpty() }
    def imageOf = { service -> "${env.ECR_REGISTRY}/${service.ecrRepo}:${env.IMAGE_TAG}" }

    // Writes the tags of one environment into the GitOps repo and waits until the store runs them.
    def deploy = { String environmentName, String promoteFrom ->
        container('tools') {
            withEnv(["DEPLOY_ENV=${environmentName}", "PROMOTE_FROM=${promoteFrom}", "APP_NAMESPACE=${environmentName}-ajmart",
                     "GITOPS_REPO=${gitopsRepo}", "ENVIRONMENTS_DIR=${environments}", "WAIT_SECONDS=${waitSeconds}",
                     "SERVICES=${changed*.name.join(' ')}"]) {
                withCredentials([gitUsernamePassword(credentialsId: 'github-creds', gitToolName: 'Default')]) {
                    sh libraryResource('update-gitops.sh')
                }
                sh libraryResource('check-version.sh')
            }
        }
    }

    pipeline {
        agent none

        options {
            disableConcurrentBuilds()
            skipDefaultCheckout()
            timeout(time: 6, unit: 'HOURS')
            buildDiscarder(logRotator(numToKeepStr: '10'))
        }

        parameters {
            booleanParam(name: 'BUILD_ALL', defaultValue: false,
                description: 'Build every service, also without a code change. Use it when ECR is new and empty.')
        }

        stages {
            stage('CI') {
                agent {
                    kubernetes {
                        cloud cloudName
                        namespace 'jenkins-ci'
                        yaml buildPod
                    }
                }
                options { timeout(time: 60, unit: 'MINUTES') }

                stages {
                    stage('Checkout') {
                        steps {
                            script {
                                begin('Checkout')
                                def scmVars = checkout(scm)
                                env.PREVIOUS_COMMIT = scmVars.GIT_PREVIOUS_SUCCESSFUL_COMMIT ?: ''
                                env.IMAGE_TAG = "${scmVars.GIT_COMMIT.take(10)}-${env.BUILD_NUMBER}"
                            }
                        }
                    }

                    stage('Find Changed Services') {
                        steps {
                            script {
                                begin('Find Changed Services')
                                def services = readYaml(file: 'services.yaml').services
                                // BUILD_ALL, first build, or the old commit is gone: build everything.
                                def comparable = !params.BUILD_ALL && env.PREVIOUS_COMMIT &&
                                    sh(script: 'git cat-file -e "$PREVIOUS_COMMIT^{commit}"', returnStatus: true) == 0
                                if (comparable) {
                                    def files = sh(script: 'git diff --name-only "$PREVIOUS_COMMIT" HEAD', returnStdout: true).trim().split('\n')
                                    changed = services.findAll { service -> files.any { it.startsWith("${service.path}/") } }
                                } else {
                                    changed = services
                                }
                                echo(changed ? "Services to build: ${changed*.name.join(', ')}" : 'No service changed. Nothing to build.')
                            }
                        }
                    }

                    stage('Test') {
                        when { expression { !changed.isEmpty() } }
                        steps {
                            script {
                                begin('Test')
                                container('node') {
                                    changed.each { service ->
                                        dir(service.path) {
                                            sh 'npm ci --no-audit --no-fund && npm audit --omit=dev --audit-level=critical && npm test'
                                        }
                                    }
                                }
                            }
                        }
                    }

                    stage('SonarQube Scan') {
                        when { expression { !changed.isEmpty() } }
                        steps {
                            script {
                                begin('SonarQube Scan')
                                // The free SonarQube keeps one branch per project, so other branches get their own project.
                                def project = env.BRANCH_NAME == deployBranch ? 'ajmart' : 'ajmart-features'
                                def scanner = tool('sonar-scanner')
                                withSonarQubeEnv('sonar-server') {
                                    withEnv(["SCANNER=${scanner}/bin/sonar-scanner", "SONAR_PROJECT=${project}"]) {
                                        sh '"$SCANNER" -Dsonar.projectKey="$SONAR_PROJECT" -Dsonar.projectName="$SONAR_PROJECT" -Dsonar.javascript.node.maxspace=1024'
                                    }
                                }
                            }
                        }
                    }

                    stage('Quality Gate') {
                        when { expression { !changed.isEmpty() } }
                        steps {
                            script {
                                begin('Quality Gate')
                                timeout(time: 10, unit: 'MINUTES') {
                                    waitForQualityGate(abortPipeline: true)
                                }
                            }
                        }
                    }

                    stage('Build Images') {
                        when { expression { deploys() } }
                        steps {
                            script {
                                begin('Build Images')
                                container('buildkit') {
                                    changed.each { service ->
                                        withEnv(["SERVICE_PATH=${service.path}", "IMAGE_FILE=${service.name}.tar"]) {
                                            sh '''
                                                buildctl-daemonless.sh build --progress plain --frontend dockerfile.v0 \
                                                    --local context="$SERVICE_PATH" --local dockerfile="$SERVICE_PATH" \
                                                    --output type=docker,dest="$IMAGE_FILE"
                                            '''
                                        }
                                    }
                                }
                            }
                        }
                    }

                    stage('Trivy Scan') {
                        when { expression { deploys() } }
                        steps {
                            script {
                                begin('Trivy Scan')
                                container('trivy') {
                                    changed.each { service ->
                                        withEnv(["IMAGE_FILE=${service.name}.tar"]) {
                                            // Shows HIGH and CRITICAL, but only a CRITICAL one with a fix stops the build.
                                            sh '''
                                                trivy image --scanners vuln --no-progress --ignore-unfixed --severity HIGH,CRITICAL --input "$IMAGE_FILE"
                                                trivy image --scanners vuln --no-progress --ignore-unfixed --severity CRITICAL --exit-code 1 --quiet --input "$IMAGE_FILE"
                                            '''
                                        }
                                    }
                                }
                            }
                        }
                    }

                    stage('Push to ECR') {
                        when { expression { deploys() } }
                        steps {
                            script {
                                begin('Push to ECR')
                                withEnv(["REGION=${region}"]) {
                                    container('tools') {
                                        def account = sh(script: 'aws sts get-caller-identity --query Account --output text', returnStdout: true).trim()
                                        env.ECR_REGISTRY = "${account}.dkr.ecr.${region}.amazonaws.com"
                                        // A login file for crane. It lives only in this pod and is valid for 12 hours.
                                        sh '''
                                            set +x
                                            umask 077
                                            mkdir -p .registry
                                            auth=$(printf 'AWS:%s' "$(aws ecr get-login-password --region "$REGION")" | base64 | tr -d '\\n')
                                            printf '{"auths":{"%s":{"auth":"%s"}}}' "$ECR_REGISTRY" "$auth" > .registry/config.json
                                        '''
                                    }
                                }
                                container('crane') {
                                    changed.each { service ->
                                        withEnv(["IMAGE=${imageOf(service)}", "IMAGE_FILE=${service.name}.tar", "DOCKER_CONFIG=${env.WORKSPACE}/.registry"]) {
                                            sh 'crane push "$IMAGE_FILE" "$IMAGE"'
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            stage('Deploy to Staging') {
                when { beforeAgent true; expression { deploys() } }
                agent {
                    kubernetes {
                        cloud cloudName
                        namespace 'jenkins-staging'
                        yaml deployPod
                    }
                }
                steps {
                    script {
                        begin('Deploy to Staging')
                        deploy('staging', '')
                    }
                }
            }

            stage('Production Approval') {
                when { expression { deploys() } }
                steps {
                    script {
                        begin('Production Approval')
                        def names = changed*.name.join(', ')
                        mail("Approval needed: ${env.JOB_NAME} #${env.BUILD_NUMBER}",
                             "Staging runs the new version of ${names} (${env.IMAGE_TAG}). Test it: ${stagingUrl}\n\n" +
                             "Then approve production, or stop it, here: ${env.BUILD_URL}input")
                        timeout(time: 4, unit: 'HOURS') {
                            def approver = input(
                                message: "Tested in staging? Deploy ${names} (${env.IMAGE_TAG}) to PRODUCTION?",
                                ok: 'Deploy to production',
                                submitter: approvers,
                                submitterParameter: 'APPROVED_BY'
                            )
                            echo "Approved by ${approver}"
                        }
                    }
                }
            }

            stage('Deploy to Production') {
                when { beforeAgent true; expression { deploys() } }
                agent {
                    kubernetes {
                        cloud cloudName
                        namespace 'jenkins-prod'
                        yaml deployPod
                    }
                }
                steps {
                    script {
                        begin('Deploy to Production')
                        deploy('production', 'staging')
                    }
                }
            }
        }

        post {
            success {
                script {
                    currentBuild.description = deploys() ? "In production: ${changed*.name.join(', ')} (${env.IMAGE_TAG})" : 'Checks passed, nothing deployed'
                }
            }
            aborted {
                script { currentBuild.description = "Stopped at: ${failedStage}" }
            }
            failure {
                script {
                    currentBuild.description = "Failed at: ${failedStage}"
                    mail("Failed: ${env.JOB_NAME} #${env.BUILD_NUMBER} at ${failedStage}", "Open the log: ${env.BUILD_URL}console")
                }
            }
        }
    }
}
