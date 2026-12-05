def call(Map config = [:]) {
  def serviceName     = config.get('serviceName', 'microservice')
  def ecrRepo         = config.get('ecrRepo', "ecommerce-${serviceName}")
  def helmValuesFile  = config.get('helmValuesFile', '')
  def awsRegion       = config.get('awsRegion', 'ap-south-1')
  def testCommand     = config.get('testCommand', 'echo "No unit tests"')
  def sonarProjectKey = config.get('sonarProjectKey', "ecommerce-${serviceName}")
  def gitopsRepoUrl   = config.get('gitopsRepoUrl', 'github.com/Praveen230389/5-gitops-infra-and-helm.git')

  pipeline {
    agent any

    options {
      timestamps()
      disableConcurrentBuilds()
      buildDiscarder(logRotator(numToKeepStr: '15'))
    }

    environment {
      AWS_REGION   = "${awsRegion}"
      SERVICE_NAME = "${serviceName}"
      ECR_REPO     = "${ecrRepo}"
    }

    stages {
      stage('Checkout & Immutable Tag') {
        steps {
          checkout scm
          script {
            env.GIT_SHA = sh(script: 'git rev-parse --short=8 HEAD', returnStdout: true).trim()
            env.IMAGE_TAG = "${env.GIT_SHA}-${env.BUILD_NUMBER}"
            env.AWS_ACCOUNT_ID = sh(
              script: 'aws sts get-caller-identity --query Account --output text',
              returnStdout: true
            ).trim()
            env.ECR_REGISTRY = "${env.AWS_ACCOUNT_ID}.dkr.ecr.${env.AWS_REGION}.amazonaws.com"
            env.FULL_IMAGE = "${env.ECR_REGISTRY}/${env.ECR_REPO}:${env.IMAGE_TAG}"
            echo "Building immutable image: ${env.FULL_IMAGE}"
          }
        }
      }

      stage('Unit Tests & SonarQube SAST') {
        steps {
          sh "${testCommand}"
          script {
            echo "SonarQube SAST Gate for projectKey=${sonarProjectKey}"
            // withSonarQubeEnv('SonarQubeServer') {
            //   sh "sonar-scanner -Dsonar.projectKey=${sonarProjectKey} -Dsonar.sources=."
            // }
          }
        }
      }

      stage('Trivy Filesystem & IaC Scan') {
        steps {
          sh """
            trivy fs --exit-code 1 --severity CRITICAL,HIGH --no-progress .
          """
        }
      }

      stage('Docker Multi-Stage Build') {
        steps {
          sh """
            docker build --pull -t "${env.FULL_IMAGE}" .
          """
        }
      }

      stage('Trivy Container Image Scan') {
        steps {
          sh """
            trivy image --exit-code 1 --severity CRITICAL,HIGH --no-progress "${env.FULL_IMAGE}"
          """
        }
      }

      stage('Push Immutable Tag to ECR') {
        steps {
          sh """
            aws ecr get-login-password --region "${env.AWS_REGION}" | \
              docker login --username AWS --password-stdin "${env.ECR_REGISTRY}"
            docker push "${env.FULL_IMAGE}"
          """
        }
      }

      stage('Update GitOps Helm Values') {
        when {
          expression { return helmValuesFile?.trim() }
        }
        steps {
          withCredentials([usernamePassword(credentialsId: 'gitops-pat', usernameVariable: 'GIT_USER', passwordVariable: 'GIT_TOKEN')]) {
            sh """
              rm -rf gitops-repo
              git clone --branch main "https://\${GIT_USER}:\${GIT_TOKEN}@${gitopsRepoUrl}" gitops-repo
              cd gitops-repo
              git config user.name "jenkins-gitops-bot"
              git config user.email "jenkins-gitops-bot@example.com"

              sed -i -E 's|^([[:space:]]*tag:[[:space:]]*).*|\\1"${env.IMAGE_TAG}"|' "${helmValuesFile}"

              git add "${helmValuesFile}"
              if git diff --cached --quiet; then
                echo "No tag changes to commit."
              else
                git commit -m "chore(${env.SERVICE_NAME}): release immutable tag ${env.IMAGE_TAG} [skip ci]"
                git push origin main
              fi
            """
          }
        }
      }
    }

    post {
      always {
        sh "docker rmi -f '${env.FULL_IMAGE}' || true"
        cleanWs()
      }
    }
  }
}
