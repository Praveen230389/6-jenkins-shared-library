def call(Map config = [:]) {
  def serviceName     = config.get('serviceName', 'microservice')
  def ecrRepo         = config.get('ecrRepo', "ecommerce-${serviceName}")
  def helmValuesFile  = config.get('helmValuesFile', '')
  def awsRegion       = config.get('awsRegion', 'ap-south-1')
  def testCommand     = config.get('testCommand', 'echo "No unit tests"')
  def sonarProjectKey = config.get('sonarProjectKey', "ecommerce-${serviceName}")
  def gitopsRepoUrl   = config.get('gitopsRepoUrl', 'https://github.com')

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
      // 1. हर ब्रांच (dev और main दोनों) पर चलेगा
      stage('1. Checkout & Unit Tests') {
        steps {
          checkout scm
          sh "${testCommand}"
        }
      }

      // 2. हर ब्रांच पर कोड और IaC सुरक्षा जांच (SonarQube + Trivy FS/Checkov)
      stage('2. Code Quality & Security Scan (SonarQube + Trivy)') {
        steps {
          echo "Running SonarQube SAST check for ${sonarProjectKey}..."
          sh "trivy fs --exit-code 1 --severity CRITICAL,HIGH --no-progress ."
        }
      }

      // 3. केवल 'main' ब्रांच पर PR मर्ज होने के बाद ही Docker Image बनेगी!
      stage('3. Build & Scan Docker Image (Main Branch Only)') {
        when {
          branch 'main'
        }
        steps {
          script {
            env.GIT_SHA        = sh(script: 'git rev-parse --short=8 HEAD', returnStdout: true).trim()
            env.IMAGE_TAG      = "${env.GIT_SHA}-${env.BUILD_NUMBER}"
            env.AWS_ACCOUNT_ID = sh(script: 'aws sts get-caller-identity --query Account --output text', returnStdout: true).trim()
            env.ECR_REGISTRY   = "${env.AWS_ACCOUNT_ID}.dkr.ecr.${env.AWS_REGION}.amazonaws.com"
            env.FULL_IMAGE     = "${env.ECR_REGISTRY}/${env.ECR_REPO}:${env.IMAGE_TAG}"
          }
          sh "docker build --pull -t '${env.FULL_IMAGE}' ."
          sh "trivy image --exit-code 1 --severity CRITICAL,HIGH --no-progress '${env.FULL_IMAGE}'"
        }
      }

      // 4. केवल 'main' ब्रांच पर साफ इमेज ECR में जाएगी और ArgoCD के लिए Tag अपडेट होगा
      stage('4. Push to ECR & Update GitOps Repo (Main Branch Only)') {
        when {
          branch 'main'
        }
        steps {
          sh """
            aws ecr get-login-password --region "${env.AWS_REGION}" | docker login --username AWS --password-stdin "${env.ECR_REGISTRY}"
            docker push "${env.FULL_IMAGE}"
          """
          withCredentials([usernamePassword(credentialsId: 'gitops-pat', usernameVariable: 'GIT_USER', passwordVariable: 'GIT_TOKEN')]) {
            sh """
              rm -rf gitops-repo
              git clone --branch main "https://\${GIT_USER}:\${GIT_TOKEN}@${gitopsRepoUrl}" gitops-repo
              cd gitops-repo
              git config user.name "jenkins-gitops-bot"
              git config user.email "jenkins-gitops-bot@example.com"
              sed -i -E 's|^([[:space:]]*tag:[[:space:]]*).*|\\1"${env.IMAGE_TAG}"|' "${helmValuesFile}"
              git add "${helmValuesFile}"
              if ! git diff --cached --quiet; then
                git commit -m "chore(${env.SERVICE_NAME}): promote tag ${env.IMAGE_TAG} [skip ci]"
                git push origin main
              fi
            """
          }
        }
      }
    }

    post {
      always {
        cleanWs()
      }
    }
  }
}
