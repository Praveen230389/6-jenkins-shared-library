def call(Map config = [:]) {
  def serviceName     = config.get('serviceName', 'microservice')
  def ecrRepo         = config.get('ecrRepo', "ecommerce-${serviceName}")
  def prodValuesFile  = config.get('helmValuesFile', "helm-charts/ecommerce-microservice-chart/values-${serviceName}.yaml").replaceFirst('^5-gitops-infra-and-helm/', '')
  def devValuesFile   = prodValuesFile.replace('.yaml', '-dev.yaml')
  def awsRegion       = config.get('awsRegion', 'ap-south-1')
  def testCommand     = config.get('testCommand', 'echo "No unit tests"')
  def sonarProjectKey = config.get('sonarProjectKey', "ecommerce-${serviceName}")
  def gitopsRepoPath  = config.get('gitopsRepoUrl', 'github.com/Praveen230389/5-gitops-infra-and-helm.git').replaceFirst('^https://', '')

  pipeline {
    agent {
      kubernetes {
        yaml """
apiVersion: v1
kind: Pod
metadata:
  labels:
    jenkins-agent: devsecops-builder
spec:
  serviceAccountName: jenkins-ci-sa
  containers:
    - name: checkov
      image: 457518777735.dkr.ecr.ap-south-1.amazonaws.com/ci-checkov:3.2.330
      command: ['cat']
      tty: true
    - name: sonar
      image: 457518777735.dkr.ecr.ap-south-1.amazonaws.com/ci-sonar-scanner:11.1
      command: ['cat']
      tty: true
    - name: kaniko
      image: 457518777735.dkr.ecr.ap-south-1.amazonaws.com/ci-kaniko:v1.23.2
      command: ['/busybox/cat']
      tty: true
    - name: trivy
      image: 457518777735.dkr.ecr.ap-south-1.amazonaws.com/ci-trivy:0.58.1
      command: ['cat']
      tty: true
"""
      }
    }

    options {
      disableConcurrentBuilds()
      buildDiscarder(logRotator(numToKeepStr: '15'))
    }

    environment {
      AWS_REGION   = "${awsRegion}"
      SERVICE_NAME = "${serviceName}"
      ECR_REPO     = "${ecrRepo}"
      ECR_REGISTRY = "457518777735.dkr.ecr.ap-south-1.amazonaws.com"
    }

    stages {
      stage('1. Checkout & Unit Tests') {
        steps {
          checkout scm
          sh "${testCommand}"
        }
      }

      stage('2. Checkov IaC & Dockerfile Security Scan') {
        steps {
          container('checkov') {
            sh "checkov -f Dockerfile --framework dockerfile --soft-fail"
          }
        }
      }

      stage('3. SonarQube SAST & Trivy Filesystem Scan') {
        steps {
          container('trivy') {
            sh "trivy fs --exit-code 1 --severity CRITICAL --no-progress ."
          }
          container('sonar') {
            withCredentials([string(credentialsId: 'sonar-token', variable: 'SONAR_TOKEN')]) {
              sh """
                sonar-scanner \
                  -Dsonar.projectKey=${sonarProjectKey} \
                  -Dsonar.sources=. \
                  -Dsonar.host.url=http://sonarqube-sonarqube.devops-tools:9000 \
                  -Dsonar.token=\${SONAR_TOKEN}
              """
            }
          }
        }
      }

      stage('4. Kaniko Rootless Build & Trivy Image Scan') {
        when {
          anyOf {
            branch 'dev'
            branch 'main'
          }
        }
        steps {
          script {
            env.GIT_SHA    = sh(script: 'git rev-parse --short=8 HEAD', returnStdout: true).trim()
            env.ENV_PREFIX = (env.BRANCH_NAME == 'main') ? 'prod' : 'dev'
            env.IMAGE_TAG  = "${env.ENV_PREFIX}-${env.GIT_SHA}-${env.BUILD_NUMBER}"
            env.FULL_IMAGE = "${env.ECR_REGISTRY}/${env.ECR_REPO}:${env.IMAGE_TAG}"
          }
          container('kaniko') {
            sh """
              mkdir -p /kaniko/.docker && echo '{"credHelpers":{"457518777735.dkr.ecr.ap-south-1.amazonaws.com":"ecr-login"}}' > /kaniko/.docker/config.json
              AWS_REGION=ap-south-1 /kaniko/executor \
                --context=\$(pwd) \
                --dockerfile=Dockerfile \
                --destination=${env.FULL_IMAGE} \
                --tar-path=built-image.tar
            """
          }
          container('trivy') {
            sh "trivy image --input built-image.tar --exit-code 1 --severity CRITICAL --no-progress"
          }
        }
      }

      stage('5. GitOps Promotion (dev -> dev branch | main -> main branch)') {
        when {
          anyOf {
            branch 'dev'
            branch 'main'
          }
        }
        steps {
          script {
            env.TARGET_BRANCH = (env.BRANCH_NAME == 'main') ? 'main' : 'dev'
            env.TARGET_VALUES = (env.BRANCH_NAME == 'main') ? "${prodValuesFile}" : "${devValuesFile}"
          }
          withCredentials([usernamePassword(credentialsId: 'gitops-pat', usernameVariable: 'GIT_USER', passwordVariable: 'GIT_TOKEN')]) {
            sh """
              rm -rf gitops-repo
              git clone --branch ${env.TARGET_BRANCH} "https://\${GIT_USER}:\${GIT_TOKEN}@${gitopsRepoPath}" gitops-repo
              cd gitops-repo
              git config user.name "jenkins-gitops-bot"
              git config user.email "jenkins-gitops-bot@example.com"
              python3 -c 'import sys; p,t=sys.argv[1],sys.argv[2]; open(p,"w").writelines([f"  tag: \"{t}\"\n" if l.lstrip().startswith("tag:") else l for l in open(p)])' "${env.TARGET_VALUES}" "${env.IMAGE_TAG}"
              git add "${env.TARGET_VALUES}"
              if ! git diff --cached --quiet; then
                git commit -m "chore(${env.SERVICE_NAME}): deploy ${env.IMAGE_TAG} to ${env.TARGET_BRANCH} [skip ci]"
                git push origin ${env.TARGET_BRANCH}
              fi
            """
          }
        }
      }
    }

    post {
      always {
        deleteDir()
      }
    }
  }
}
